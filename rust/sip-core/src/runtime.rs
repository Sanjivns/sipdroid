//! Tokio runtime that connects the transport-free `SipEngine` to real UDP/TCP
//! SIP sockets and the RTP audio pipeline.
//!
//! The Android audio threads only touch the lock-free PCM rings. SIP, RTP and
//! jitter work happen on tokio workers; the engine mutex is never held across
//! network I/O or a JNI callback.

use std::collections::VecDeque;
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use rand::Rng;
use tokio::net::{TcpStream, UdpSocket};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};
use tokio::sync::Notify;
use tokio::time::{interval, MissedTickBehavior};

use crate::codec::{CodecPreference, FRAME_SAMPLES};
use crate::dtmf::DtmfEvent;
use crate::engine::{
    is_keepalive, is_private_ip, AccountConfig, EngineAction, SipEngine, Transport,
};
use crate::jitter::JitterBuffer;
use crate::pcm_ring::PcmRing;
use crate::rtp::{RtpEndpoint, RtpPacket};
use crate::sdp::Direction;
use crate::sip::SipMessage;
use crate::stun;

const TICK_MS: u64 = 100;
const FRAME_MS: u64 = 20;
const RING_SAMPLES: usize = 2048; // ~256 ms TX headroom, rounded to a power of two
const TCP_BUFFER_LIMIT: usize = 256 * 1024;
/// Loss is judged over roughly the last 100 RX frames (2 s at 20 ms).
const QUALITY_WINDOW_FRAMES: u32 = 100;
/// A call that stops receiving RTP for this long is graded Poor.
const RTP_STALL_MS: u64 = 1_500;
const NOMINAL_INTERVAL_MS: f32 = 20.0;
const JITTER_SMOOTHING: f32 = 0.1;

pub trait CoreCallbacks: Send + Sync {
    fn on_registration_state(&self, registered: bool, reason: &str);
    fn on_call_state(&self, state: i32, remote_uri: &str, display_name: &str, detail: &str);
    fn on_media_active(&self, active: bool, sample_rate: u32);
}

#[derive(Debug, Clone)]
pub struct CoreConfig {
    pub username: String,
    pub password: String,
    pub server: String,
    pub port: u16,
    pub transport: Transport,
    pub codec_preference: CodecPreference,
    pub stun_enabled: bool,
}

#[derive(Debug, Clone, Copy)]
struct ActiveMedia {
    endpoint: RtpEndpoint,
    codec: crate::codec::Codec,
    dtmf_payload_type: Option<u8>,
    direction: Direction,
    early: bool,
    learned: Option<SocketAddr>,
}

#[derive(Debug, Clone, Copy)]
struct QueuedDtmf {
    tone: crate::dtmf::DtmfTone,
    payload_type: u8,
}

/// Re-frames non-20 ms G.711 payloads (10/30/40 ms) into 20 ms frames.
///
/// Carriers that packetise at other block sizes would otherwise be truncated
/// (30/40 ms) or stretched (10 ms); here every incoming sample is kept and
/// emitted as whole 160-sample frames with a synthetic, gap-free sequence.
#[derive(Default)]
struct Reframe {
    residual: VecDeque<i16>,
    ssrc: Option<u32>,
    last_input: Option<u16>,
    next_output: u16,
}

impl Reframe {
    fn reset(&mut self) {
        self.residual.clear();
        self.ssrc = None;
        self.last_input = None;
    }

    /// Aligns the output sequence with an incoming packet, dropping any
    /// partial frame after an SSRC change or an input sequence gap.
    fn begin(&mut self, ssrc: u32, sequence: u16) {
        let gap = match (self.ssrc, self.last_input) {
            (Some(prev_ssrc), Some(prev_seq)) => {
                prev_ssrc != ssrc || sequence != prev_seq.wrapping_add(1)
            }
            _ => true,
        };
        if gap {
            self.residual.clear();
            self.ssrc = Some(ssrc);
            self.next_output = sequence;
        }
        self.last_input = Some(sequence);
    }

    fn push(&mut self, samples: &[i16]) {
        self.residual.extend(samples.iter().copied());
    }

    fn next_frame(&mut self) -> Option<(u16, [i16; FRAME_SAMPLES])> {
        if self.residual.len() < FRAME_SAMPLES {
            return None;
        }
        let mut frame = [0i16; FRAME_SAMPLES];
        for slot in &mut frame {
            *slot = self.residual.pop_front().unwrap_or(0);
        }
        let sequence = self.next_output;
        self.next_output = self.next_output.wrapping_add(1);
        Some((sequence, frame))
    }
}

/// Fixed-window packet-loss and jitter meter; only the RTP receive task touches
/// it. Produces a 0..=4 level (4 excellent .. 1 poor; 0 while connecting).
struct QualityWindow {
    last_sequence: Option<u16>,
    frames: u32,
    lost: u32,
    jitter_ms: f32,
    last_arrival: Option<Instant>,
    level: i32,
}

impl QualityWindow {
    fn new() -> Self {
        Self {
            last_sequence: None,
            frames: 0,
            lost: 0,
            jitter_ms: 0.0,
            last_arrival: None,
            level: 0,
        }
    }

    fn record(&mut self, sequence: u16, arrival: Instant) {
        // RFC 3550-style interarrival jitter, smoothed, in milliseconds.
        if let Some(previous) = self.last_arrival {
            let delta = arrival.saturating_duration_since(previous).as_secs_f32() * 1000.0;
            let deviation = (delta - NOMINAL_INTERVAL_MS).abs();
            self.jitter_ms = if self.jitter_ms <= 0.0 {
                deviation
            } else {
                self.jitter_ms + JITTER_SMOOTHING * (deviation - self.jitter_ms)
            };
        }
        self.last_arrival = Some(arrival);

        match self.last_sequence {
            Some(previous) => {
                let gap = sequence.wrapping_sub(previous.wrapping_add(1)) as i16;
                if gap > 0 {
                    self.lost += gap as u32;
                    self.frames += 1 + gap as u32;
                } else {
                    self.frames += 1;
                }
            }
            None => self.frames += 1,
        }
        self.last_sequence = Some(sequence);

        self.level = self.grade();
        if self.frames >= QUALITY_WINDOW_FRAMES {
            self.frames = 0;
            self.lost = 0;
        }
    }

    fn grade(&self) -> i32 {
        if self.frames == 0 {
            return self.level;
        }
        let loss_pct = self.lost as f32 * 100.0 / self.frames as f32;
        if loss_pct < 1.0 && self.jitter_ms < 20.0 {
            4
        } else if loss_pct < 3.0 && self.jitter_ms < 40.0 {
            3
        } else if loss_pct < 7.0 && self.jitter_ms < 70.0 {
            2
        } else {
            1
        }
    }

    fn level(&self) -> i32 {
        self.level
    }
}

struct Shared {
    media: Mutex<Option<ActiveMedia>>,
    jitter: Mutex<JitterBuffer>,
    dtmf: Mutex<VecDeque<QueuedDtmf>>,
    reframe: Mutex<Reframe>,
    tx: PcmRing,
    tx_notify: Notify,
    muted: AtomicBool,
    rx_packets: AtomicU64,
    tx_packets: AtomicU64,
    rx_bad_pt: AtomicU64,
    rx_bad_src: AtomicU64,
    rx_last_bytes: AtomicUsize,
    /// 0 connecting/idle, 1 poor, 2 fair, 3 good, 4 excellent.
    quality: AtomicI32,
    /// Milliseconds since core start of the last accepted RTP packet (0=none).
    last_rx_ms: AtomicU64,
}

impl Shared {
    fn new() -> Self {
        Self {
            media: Mutex::new(None),
            jitter: Mutex::new(JitterBuffer::new()),
            dtmf: Mutex::new(VecDeque::new()),
            reframe: Mutex::new(Reframe::default()),
            tx: PcmRing::new(RING_SAMPLES),
            tx_notify: Notify::new(),
            muted: AtomicBool::new(false),
            rx_packets: AtomicU64::new(0),
            tx_packets: AtomicU64::new(0),
            rx_bad_pt: AtomicU64::new(0),
            rx_bad_src: AtomicU64::new(0),
            rx_last_bytes: AtomicUsize::new(0),
            quality: AtomicI32::new(0),
            last_rx_ms: AtomicU64::new(0),
        }
    }

    fn reset_stats(&self) {
        self.rx_packets.store(0, Ordering::Relaxed);
        self.tx_packets.store(0, Ordering::Relaxed);
        self.rx_bad_pt.store(0, Ordering::Relaxed);
        self.rx_bad_src.store(0, Ordering::Relaxed);
        self.rx_last_bytes.store(0, Ordering::Relaxed);
        self.last_rx_ms.store(0, Ordering::Relaxed);
    }

    /// Drops the meter to Poor when an active, receiving call goes silent so the
    /// UI does not keep showing "Excellent" through an RTP stall.
    fn refresh_quality(&self, now_ms: u64) {
        let Some(media) = self.media() else {
            return;
        };
        if !matches!(media.direction, Direction::SendRecv | Direction::RecvOnly) {
            return;
        }
        let last = self.last_rx_ms.load(Ordering::Relaxed);
        if last != 0 && now_ms.saturating_sub(last) > RTP_STALL_MS {
            self.quality.store(1, Ordering::Relaxed);
        }
    }

    fn log_stats(&self, reason: &str, pt: u8) {
        let rx = self.rx_packets.load(Ordering::Relaxed);
        let tx = self.tx_packets.load(Ordering::Relaxed);
        let bad_pt = self.rx_bad_pt.load(Ordering::Relaxed);
        let bad_src = self.rx_bad_src.load(Ordering::Relaxed);
        let bytes = self.rx_last_bytes.load(Ordering::Relaxed);
        let (p1, p2, resync) = {
            let jitter = lock(&self.jitter);
            let q = jitter.queued_packets();
            let tgt = jitter.target_packets();
            let miss = jitter.missing_count();
            let late = jitter.late_count();
            let dropped = jitter.dropped_count();
            let trim = jitter.trimmed_count();
            let resync = jitter.resync_count();
            let p1 = format!("rtp {reason}: pt={pt} bytes={bytes} rx={rx} tx={tx}");
            let p2 = format!("q={q} tgt={tgt} miss={miss} late={late} drop={dropped} trim={trim}");
            (p1, p2, resync)
        };
        log::info!("{p1} bad_pt={bad_pt} bad_src={bad_src} {p2} resync={resync}");
    }

    fn media(&self) -> Option<ActiveMedia> {
        *lock(&self.media)
    }

    fn set_media(&self, media: ActiveMedia) {
        let mut slot = lock(&self.media);
        let reset = match slot.as_ref() {
            Some(old) => {
                old.endpoint != media.endpoint
                    || old.codec != media.codec
                    // 183 early media -> 200 OK: an SBC may switch its source
                    // UDP port on answer even when the SDP endpoint is the
                    // same, so re-learn the source.
                    || (old.early && !media.early)
            }
            None => true,
        };
        if !reset {
            let learned = slot.as_ref().and_then(|old| old.learned);
            let mut media = media;
            media.learned = learned;
            *slot = Some(media);
            return;
        }
        slot.take();
        *slot = Some(media);
        drop(slot);
        lock(&self.jitter).reset();
        lock(&self.reframe).reset();
        self.quality.store(0, Ordering::Relaxed);
        self.reset_stats();
    }

    fn clear_media(&self) {
        let prev = lock(&self.media).take();
        lock(&self.dtmf).clear();
        lock(&self.reframe).reset();
        self.quality.store(0, Ordering::Relaxed);
        self.tx.discard();
        if let Some(media) = prev {
            let rx = self.rx_packets.load(Ordering::Relaxed);
            let tx = self.tx_packets.load(Ordering::Relaxed);
            if rx > 0 || tx > 0 {
                self.log_stats("end", media.codec.payload_type());
            }
            lock(&self.jitter).reset();
            self.reset_stats();
        }
    }

    fn latch_source(&self, source: SocketAddr) {
        let mut slot = lock(&self.media);
        if let Some(media) = slot.as_mut() {
            if media.learned.is_none() {
                media.learned = Some(source);
            }
        }
    }

    fn accepts_source(&self, source: SocketAddr) -> bool {
        match self.media() {
            Some(media) => media.learned.is_none() || media.learned == Some(source),
            None => false,
        }
    }

    fn queue_dtmf(&self, tone: QueuedDtmf) {
        lock(&self.dtmf).push_back(tone);
        self.tx_notify.notify_one();
    }

    fn take_dtmf(&self) -> Option<QueuedDtmf> {
        lock(&self.dtmf).pop_front()
    }
}

enum NetCommand {
    Udp {
        bytes: Vec<u8>,
        destination: SocketAddr,
    },
    Tcp {
        bytes: Vec<u8>,
    },
}

struct NetworkSetup {
    registrar: SocketAddr,
    domain: String,
    local: SocketAddr,
    rtp_port: u16,
    sip_udp: Option<Arc<UdpSocket>>,
    tcp: Option<Arc<TcpStream>>,
    rtp: Arc<UdpSocket>,
    peer: SocketAddr,
    /// Public SIP mapping discovered with STUN, when the local address is NATed.
    nat_contact: Option<SocketAddr>,
}

pub struct NativeCore {
    runtime: Mutex<Option<Runtime>>,
    engine: Arc<Mutex<SipEngine>>,
    shared: Arc<Shared>,
    net_tx: UnboundedSender<NetCommand>,
    callbacks: Arc<dyn CoreCallbacks>,
    transport: Transport,
    start: Instant,
}

impl NativeCore {
    pub fn start(config: CoreConfig, callbacks: Arc<dyn CoreCallbacks>) -> Result<Self, String> {
        let runtime = Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|error| format!("tokio runtime: {error}"))?;
        let mut config = config;
        if config.port == 0 {
            config.port = 5060;
        }
        let setup = runtime.block_on(setup_network(&config))?;
        let rtp_socket = Arc::clone(&setup.rtp);

        let account = AccountConfig::new(
            config.username.clone(),
            config.password.clone(),
            setup.domain.clone(),
            config.port,
            config.transport,
            setup.local,
            setup.registrar,
        )
        .with_rtp_port(setup.rtp_port)
        .with_display_name(config.username.clone())
        .with_codec_preference(config.codec_preference)
        .with_stun_enabled(config.stun_enabled);

        let start = Instant::now();
        let mut engine = SipEngine::new(account);
        if let Some(mapped) = setup.nat_contact {
            engine.set_nat_contact(mapped);
        }
        let initial = engine.register(0);
        let engine = Arc::new(Mutex::new(engine));
        let shared = Arc::new(Shared::new());
        let (net_tx, net_rx) = unbounded_channel();

        spawn_network(
            &runtime,
            config.transport,
            setup,
            Arc::clone(&engine),
            Arc::clone(&shared),
            Arc::clone(&callbacks),
            net_tx.clone(),
            start,
            net_rx,
        );
        spawn_rtp(
            &runtime,
            Arc::clone(&rtp_socket),
            Arc::clone(&shared),
            start,
        );
        spawn_tick_loop(
            &runtime,
            Arc::clone(&engine),
            Arc::clone(&shared),
            Arc::clone(&callbacks),
            net_tx.clone(),
            config.transport,
            start,
        );
        spawn_media(&runtime, Arc::clone(&shared), rtp_socket);

        let core = Self {
            runtime: Mutex::new(Some(runtime)),
            engine,
            shared,
            net_tx,
            callbacks,
            transport: config.transport,
            start,
        };
        core.emit(initial);
        Ok(core)
    }

    pub fn unregister(&self) {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.unregister(self.now())
        };
        self.emit(actions);
    }

    pub fn on_network_changed(&self) {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.on_network_changed(self.now())
        };
        self.emit(actions);
    }

    pub fn place_call(&self, target: &str) -> bool {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.place_call(target, self.now())
        };
        match actions {
            Some(actions) => {
                self.emit(actions);
                true
            }
            None => false,
        }
    }

    pub fn answer_call(&self) {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.answer_call()
        };
        self.emit(actions);
    }

    pub fn hangup_call(&self) {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.hangup_call(self.now())
        };
        self.emit(actions);
    }

    pub fn set_held(&self, held: bool) {
        let actions = {
            let mut engine = lock(&self.engine);
            engine.set_held(held, self.now())
        };
        self.emit(actions);
    }

    pub fn send_dtmf(&self, digit: char) {
        let action = {
            let mut engine = lock(&self.engine);
            engine.send_dtmf(digit)
        };
        if let Some(action) = action {
            self.emit(vec![action]);
        }
    }

    pub fn set_muted(&self, muted: bool) {
        self.shared.muted.store(muted, Ordering::Relaxed);
    }

    pub fn set_codec_preference(&self, preference: CodecPreference) {
        lock(&self.engine).set_codec_preference(preference);
    }

    pub fn write_tx_pcm(&self, samples: &[i16]) {
        self.shared.tx.write(samples);
        self.shared.tx_notify.notify_one();
    }

    pub fn read_rx_pcm(&self, out: &mut [i16]) -> usize {
        if out.len() < FRAME_SAMPLES {
            return 0;
        }
        let Some(media) = self.shared.media() else {
            out[..FRAME_SAMPLES].fill(0);
            return FRAME_SAMPLES;
        };
        let frame = lock(&self.shared.jitter).pull();
        if matches!(media.direction, Direction::SendRecv | Direction::RecvOnly) {
            out[..FRAME_SAMPLES].copy_from_slice(&frame.samples);
        } else {
            out[..FRAME_SAMPLES].fill(0);
        }
        FRAME_SAMPLES
    }

    pub fn has_active_call(&self) -> bool {
        lock(&self.engine).call_state() != crate::engine::CallState::Idle
    }

    /// 0 unknown/idle, 1 good, 2 fair, 3 poor; updated by the RTP task.
    pub fn call_quality(&self) -> i32 {
        self.shared.quality.load(Ordering::Relaxed)
    }

    fn now(&self) -> u64 {
        elapsed_ms(self.start)
    }

    /// Waits briefly for queued sends (e.g. a final Expires: 0) and releases
    /// the SIP socket before a replacement core binds the same preferred port.
    pub fn shutdown(&self) {
        if let Some(runtime) = lock(&self.runtime).take() {
            runtime.shutdown_timeout(Duration::from_millis(200));
        }
    }

    fn emit(&self, actions: Vec<EngineAction>) {
        emit_actions(
            actions,
            self.transport,
            &self.shared,
            self.callbacks.as_ref(),
            &self.net_tx,
        );
    }
}

impl Drop for NativeCore {
    fn drop(&mut self) {
        if let Some(runtime) = lock(&self.runtime).take() {
            runtime.shutdown_background();
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn elapsed_ms(start: Instant) -> u64 {
    start.elapsed().as_millis() as u64
}

/// Reuses a stable local SIP port across restarts so the registrar updates the
/// same Contact instead of accumulating a graveyard of ephemeral bindings.
async fn bind_sip_socket(ip: IpAddr) -> Result<UdpSocket, String> {
    for port in [5062u16, 5064] {
        match UdpSocket::bind(SocketAddr::new(ip, port)).await {
            Ok(socket) => {
                log::info!("SIP UDP using stable local port {port}");
                return Ok(socket);
            }
            Err(error) => {
                log::info!("SIP UDP local port {port} unavailable: {error}");
            }
        }
    }
    UdpSocket::bind(SocketAddr::new(ip, 0))
        .await
        .map_err(|error| format!("bind SIP socket: {error}"))
}

async fn setup_network(config: &CoreConfig) -> Result<NetworkSetup, String> {
    let server = normalize_server(&config.server)?;
    let port = if config.port == 0 { 5060 } else { config.port };
    let peers: Vec<SocketAddr> = tokio::time::timeout(
        Duration::from_secs(10),
        tokio::net::lookup_host((server.as_str(), port)),
    )
    .await
    .map_err(|_| "server lookup timed out".to_string())?
    .map_err(|error| format!("server lookup: {error}"))?
    .collect();
    let registrar = *peers
        .first()
        .ok_or_else(|| "server lookup returned no addresses".to_string())?;

    let any = if registrar.is_ipv4() {
        "0.0.0.0:0"
    } else {
        "[::]:0"
    };
    let probe = UdpSocket::bind(any)
        .await
        .map_err(|error| format!("bind probe: {error}"))?;
    probe
        .connect(registrar)
        .await
        .map_err(|error| format!("probe connect: {error}"))?;
    let local_ip = probe
        .local_addr()
        .map_err(|error| format!("probe local address: {error}"))?
        .ip();
    drop(probe);
    if local_ip.is_unspecified() {
        return Err("no local network address".to_string());
    }

    let (sip_udp, tcp, local) = match config.transport {
        Transport::Udp => {
            let socket = bind_sip_socket(local_ip).await?;
            let local = socket
                .local_addr()
                .map_err(|error| format!("SIP local address: {error}"))?;
            (Some(Arc::new(socket)), None, local)
        }
        Transport::Tcp => {
            let stream =
                tokio::time::timeout(Duration::from_secs(10), TcpStream::connect(registrar))
                    .await
                    .map_err(|_| "TCP connect timed out".to_string())?
                    .map_err(|error| format!("TCP connect: {error}"))?;
            let local = stream
                .local_addr()
                .map_err(|error| format!("TCP local address: {error}"))?;
            (None, Some(Arc::new(stream)), local)
        }
    };

    match config.transport {
        Transport::Udp => log::info!("SIP UDP bound local={local} registrar={registrar}"),
        Transport::Tcp => log::info!("SIP TCP connected local={local} registrar={registrar}"),
    }

    // Behind NAT the registrar would otherwise learn only our RFC1918 Contact
    // and incoming INVITEs would never be routed back. Learn the real mapping
    // on the very SIP socket before the first REGISTER, bounded so an
    // unreachable STUN server can never block registration.
    let nat_contact = match (&sip_udp, config.transport) {
        (Some(socket), Transport::Udp) if is_private_ip(local_ip) => {
            if config.stun_enabled {
                discover_nat(socket.as_ref(), local).await
            } else {
                log::info!("SIP STUN disabled; keeping local Contact for server NAT traversal");
                None
            }
        }
        _ => None,
    };

    let rtp = UdpSocket::bind(any)
        .await
        .map_err(|error| format!("bind RTP socket: {error}"))?;
    let rtp_port = rtp
        .local_addr()
        .map_err(|error| format!("RTP local address: {error}"))?
        .port();
    Ok(NetworkSetup {
        registrar,
        domain: server,
        local,
        rtp_port,
        sip_udp,
        tcp,
        rtp: Arc::new(rtp),
        peer: registrar,
        nat_contact,
    })
}

/// Learns the public SIP `SocketAddr` from STUN only when the mapping is a
/// port-preserving cone NAT; symmetric CGNAT keeps the local Contact so the
/// server's own NAT traversal can route INVITEs to the REGISTER source.
async fn discover_nat(socket: &UdpSocket, local: SocketAddr) -> Option<SocketAddr> {
    let attempt = tokio::time::timeout(Duration::from_millis(1500), async {
        // A short per-server budget keeps both queries inside the total window.
        let google = tokio::time::timeout(
            Duration::from_millis(700),
            try_stun(socket, "stun.l.google.com:19302"),
        )
        .await
        .ok()
        .flatten();
        let cloudflare = tokio::time::timeout(
            Duration::from_millis(700),
            try_stun(socket, "stun.cloudflare.com:3478"),
        )
        .await
        .ok()
        .flatten();
        (google, cloudflare)
    })
    .await;
    let (google, cloudflare) = match attempt {
        Ok(answers) => answers,
        Err(_) => {
            log::info!("SIP STUN unavailable: timed out");
            return None;
        }
    };
    if let Some(mapped) = stun::cone_mapping(local, &[google, cloudflare]) {
        log::info!("SIP STUN mapped={mapped} (local={local})");
        return Some(mapped);
    }
    if google.is_some() || cloudflare.is_some() {
        log::info!(
            "SIP STUN symmetric NAT detected ({} vs {}); keeping local Contact for server NAT traversal",
            describe_stun(google),
            describe_stun(cloudflare),
        );
        return None;
    }
    log::info!("SIP STUN unavailable: no binding response");
    None
}

fn describe_stun(mapped: Option<SocketAddr>) -> String {
    mapped
        .map(|addr| addr.to_string())
        .unwrap_or_else(|| "no response".to_string())
}

async fn try_stun(socket: &UdpSocket, server: &str) -> Option<SocketAddr> {
    let want_ipv4 = socket
        .local_addr()
        .map(|addr| addr.is_ipv4())
        .unwrap_or(true);
    let peer = tokio::net::lookup_host(server)
        .await
        .ok()?
        .find(|address| address.is_ipv4() == want_ipv4)?;
    let (request, transaction) = stun::binding_request();
    socket.send_to(&request, peer).await.ok()?;
    let mut buffer = [0u8; 512];
    loop {
        let (length, from) = socket.recv_from(&mut buffer).await.ok()?;
        if from != peer {
            continue;
        }
        if let Some(mapped) = stun::parse_response(&buffer[..length], &transaction) {
            return Some(mapped);
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn spawn_network(
    runtime: &Runtime,
    transport: Transport,
    setup: NetworkSetup,
    engine: Arc<Mutex<SipEngine>>,
    shared: Arc<Shared>,
    callbacks: Arc<dyn CoreCallbacks>,
    net_tx: UnboundedSender<NetCommand>,
    start: Instant,
    net_rx: UnboundedReceiver<NetCommand>,
) {
    match transport {
        Transport::Udp => {
            if let Some(socket) = setup.sip_udp {
                spawn_udp_receiver(
                    runtime,
                    Arc::clone(&socket),
                    Arc::clone(&engine),
                    Arc::clone(&shared),
                    Arc::clone(&callbacks),
                    net_tx,
                    start,
                );
                runtime.spawn(udp_sender(socket, net_rx));
            }
        }
        Transport::Tcp => {
            if let Some(stream) = setup.tcp {
                spawn_tcp_receiver(
                    runtime,
                    Arc::clone(&stream),
                    setup.peer,
                    Arc::clone(&engine),
                    Arc::clone(&shared),
                    Arc::clone(&callbacks),
                    net_tx,
                    start,
                );
                runtime.spawn(tcp_sender(stream, net_rx));
            }
        }
    }
}

fn spawn_udp_receiver(
    runtime: &Runtime,
    socket: Arc<UdpSocket>,
    engine: Arc<Mutex<SipEngine>>,
    shared: Arc<Shared>,
    callbacks: Arc<dyn CoreCallbacks>,
    net_tx: UnboundedSender<NetCommand>,
    start: Instant,
) {
    runtime.spawn(async move {
        let mut buffer = [0u8; 65535];
        loop {
            match socket.recv_from(&mut buffer).await {
                Ok((length, source)) => {
                    let datagram = &buffer[..length];
                    if length > 4 && !is_keepalive(datagram) && SipMessage::parse(datagram).is_err()
                    {
                        log::warn!(
                            "SIP RX unexpected UDP datagram from {source} ({length}B): {}",
                            first_line(datagram),
                        );
                    }
                    let actions = {
                        let mut engine = lock(&engine);
                        engine.handle_datagram(datagram, source, elapsed_ms(start))
                    };
                    emit_actions(
                        actions,
                        Transport::Udp,
                        &shared,
                        callbacks.as_ref(),
                        &net_tx,
                    );
                }
                Err(error) => log::warn!("SIP UDP receive: {error}"),
            }
        }
    });
}

async fn udp_sender(socket: Arc<UdpSocket>, mut receiver: UnboundedReceiver<NetCommand>) {
    while let Some(command) = receiver.recv().await {
        if let NetCommand::Udp { bytes, destination } = command {
            if let Err(error) = socket.send_to(&bytes, destination).await {
                log::warn!("SIP UDP send to {destination}: {error}");
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn spawn_tcp_receiver(
    runtime: &Runtime,
    stream: Arc<TcpStream>,
    peer: SocketAddr,
    engine: Arc<Mutex<SipEngine>>,
    shared: Arc<Shared>,
    callbacks: Arc<dyn CoreCallbacks>,
    net_tx: UnboundedSender<NetCommand>,
    start: Instant,
) {
    runtime.spawn(async move {
        let mut buffer = Vec::with_capacity(8192);
        let mut chunk = [0u8; 4096];
        loop {
            if let Err(error) = stream.readable().await {
                log::warn!("SIP TCP readable: {error}");
                break;
            }
            match stream.try_read(&mut chunk) {
                Ok(0) => {
                    callbacks.on_registration_state(false, "Connection closed");
                    break;
                }
                Ok(length) => {
                    buffer.extend_from_slice(&chunk[..length]);
                    if buffer.len() > TCP_BUFFER_LIMIT {
                        buffer.clear();
                        callbacks.on_registration_state(false, "SIP message too large");
                        continue;
                    }
                    for message in drain_messages(&mut buffer) {
                        let actions = {
                            let mut engine = lock(&engine);
                            engine.handle_datagram(&message, peer, elapsed_ms(start))
                        };
                        emit_actions(
                            actions,
                            Transport::Tcp,
                            &shared,
                            callbacks.as_ref(),
                            &net_tx,
                        );
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
                Err(error) => {
                    log::warn!("SIP TCP read: {error}");
                    callbacks.on_registration_state(false, "Connection lost");
                    break;
                }
            }
        }
    });
}

async fn tcp_sender(stream: Arc<TcpStream>, mut receiver: UnboundedReceiver<NetCommand>) {
    while let Some(command) = receiver.recv().await {
        let NetCommand::Tcp { bytes } = command else {
            continue;
        };
        let mut offset = 0;
        while offset < bytes.len() {
            if let Err(error) = stream.writable().await {
                log::warn!("SIP TCP writable: {error}");
                return;
            }
            match stream.try_write(&bytes[offset..]) {
                Ok(0) => return,
                Ok(written) => offset += written,
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
                Err(error) => {
                    log::warn!("SIP TCP write: {error}");
                    return;
                }
            }
        }
    }
}

fn drain_messages(buffer: &mut Vec<u8>) -> Vec<Vec<u8>> {
    let mut messages = Vec::new();
    while let Some((head_end, body_start)) = header_end(buffer) {
        let content_length = std::str::from_utf8(&buffer[..head_end])
            .ok()
            .and_then(content_length)
            .unwrap_or(0);
        let total = body_start.saturating_add(content_length);
        if buffer.len() < total {
            break;
        }
        messages.push(buffer.drain(..total).collect());
    }
    messages
}

fn header_end(buffer: &[u8]) -> Option<(usize, usize)> {
    let mut index = 0;
    while index + 1 < buffer.len() {
        if buffer[index] == b'\r'
            && buffer[index + 1] == b'\n'
            && buffer.get(index + 2) == Some(&b'\r')
            && buffer.get(index + 3) == Some(&b'\n')
        {
            return Some((index, index + 4));
        }
        if buffer[index] == b'\n' && buffer[index + 1] == b'\n' {
            return Some((index, index + 2));
        }
        index += 1;
    }
    None
}

fn content_length(headers: &str) -> Option<usize> {
    for line in headers.split('\n') {
        let line = line.trim_end_matches('\r');
        let Some((name, value)) = line.split_once(':') else {
            continue;
        };
        let name = name.trim();
        if name.eq_ignore_ascii_case("Content-Length") || name.eq_ignore_ascii_case("l") {
            return value.trim().parse().ok();
        }
    }
    None
}

/// First line of a SIP message (start line only); never exposes header values.
fn first_line(bytes: &[u8]) -> String {
    let end = bytes
        .windows(2)
        .position(|pair| pair == b"\r\n")
        .unwrap_or(bytes.len());
    String::from_utf8_lossy(&bytes[..end.min(200)]).into_owned()
}

fn spawn_tick_loop(
    runtime: &Runtime,
    engine: Arc<Mutex<SipEngine>>,
    shared: Arc<Shared>,
    callbacks: Arc<dyn CoreCallbacks>,
    net_tx: UnboundedSender<NetCommand>,
    transport: Transport,
    start: Instant,
) {
    runtime.spawn(async move {
        let mut ticker = interval(Duration::from_millis(TICK_MS));
        ticker.set_missed_tick_behavior(MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            let now = elapsed_ms(start);
            let actions = {
                let mut engine = lock(&engine);
                engine.tick(now)
            };
            shared.refresh_quality(now);
            emit_actions(actions, transport, &shared, callbacks.as_ref(), &net_tx);
        }
    });
}

fn spawn_media(runtime: &Runtime, shared: Arc<Shared>, socket: Arc<UdpSocket>) {
    let rtp_shared = Arc::clone(&shared);
    runtime.spawn(async move {
        let mut sequence: u16 = rand::thread_rng().gen();
        let mut timestamp: u32 = rand::thread_rng().gen();
        let ssrc: u32 = rand::thread_rng().gen();
        let mut pcm = [0i16; FRAME_SAMPLES];
        loop {
            let wait = Duration::from_millis(FRAME_MS);
            let _ = tokio::time::timeout(wait, rtp_shared.tx_notify.notified()).await;
            if let Some(media) = rtp_shared.media() {
                if matches!(media.direction, Direction::SendRecv | Direction::SendOnly) {
                    let destination = media
                        .learned
                        .unwrap_or(SocketAddr::new(media.endpoint.ip, media.endpoint.port));
                    while let Some(queued) = rtp_shared.take_dtmf() {
                        let tone = queued.tone;
                        let pt = queued.payload_type;
                        let packets = tone.packets(sequence, timestamp, ssrc, pt);
                        let count = packets.len() as u16;
                        for packet in packets {
                            let bytes = packet.to_bytes();
                            if let Err(error) = socket.send_to(&bytes, destination).await {
                                log::debug!("RTP send to {destination}: {error}");
                            }
                        }
                        sequence = sequence.wrapping_add(count);
                        let advance = (u32::from(queued.tone.duration_ms) / 20).max(1) * 160;
                        timestamp = timestamp.wrapping_add(advance);
                    }
                }
            }
            while rtp_shared.tx.len() >= FRAME_SAMPLES {
                let read = rtp_shared.tx.read(&mut pcm);
                if read < FRAME_SAMPLES {
                    break;
                }
                let Some(media) = rtp_shared.media() else {
                    continue;
                };
                if !matches!(media.direction, Direction::SendRecv | Direction::SendOnly) {
                    continue;
                }
                if rtp_shared.muted.load(Ordering::Relaxed) {
                    pcm.fill(0);
                }
                let destination = media
                    .learned
                    .unwrap_or(SocketAddr::new(media.endpoint.ip, media.endpoint.port));
                let mut encoded = [0u8; FRAME_SAMPLES];
                media.codec.encode(&pcm, &mut encoded);
                let packet = RtpPacket {
                    marker: false,
                    payload_type: media.codec.payload_type(),
                    sequence,
                    timestamp,
                    ssrc,
                    payload: encoded.to_vec(),
                };
                let bytes = packet.to_bytes();
                if let Err(error) = socket.send_to(&bytes, destination).await {
                    log::debug!("RTP send to {destination}: {error}");
                } else {
                    rtp_shared.tx_packets.fetch_add(1, Ordering::Relaxed);
                }
                sequence = sequence.wrapping_add(1);
                timestamp = timestamp.wrapping_add(FRAME_SAMPLES as u32);
            }
        }
    });
}

fn spawn_rtp(runtime: &Runtime, socket: Arc<UdpSocket>, shared: Arc<Shared>, start: Instant) {
    let receive_socket = Arc::clone(&socket);
    runtime.spawn(async move {
        let mut buffer = [0u8; 2048];
        let mut quality = QualityWindow::new();
        loop {
            match receive_socket.recv_from(&mut buffer).await {
                Ok((length, source)) => {
                    let Ok(packet) = RtpPacket::parse(&buffer[..length]) else {
                        continue;
                    };
                    let Some(media) = shared.media() else {
                        continue;
                    };
                    if Some(packet.payload_type) == media.dtmf_payload_type {
                        if let Some(event) = DtmfEvent::parse(&packet.payload) {
                            log::trace!("DTMF event {} end={}", event.code, event.end);
                        }
                        continue;
                    }
                    if packet.payload_type != media.codec.payload_type() {
                        shared.rx_bad_pt.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                    if !shared.accepts_source(source) {
                        shared.rx_bad_src.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                    shared.latch_source(source);
                    let payload_len = packet.payload.len();
                    shared.rx_last_bytes.store(payload_len, Ordering::Relaxed);
                    if payload_len == FRAME_SAMPLES {
                        // Zero-allocation fast path for the usual 20 ms block.
                        let mut samples = [0i16; FRAME_SAMPLES];
                        let decoded = media.codec.decode(&packet.payload, &mut samples);
                        if decoded == 0 {
                            continue;
                        }
                        if decoded < FRAME_SAMPLES {
                            samples[decoded..].fill(0);
                        }
                        // A 20 ms packet ends any partial re-framing left by a
                        // previous 10/30/40 ms block size.
                        let mut reframe = lock(&shared.reframe);
                        if reframe.ssrc.is_some() {
                            reframe.reset();
                        }
                        drop(reframe);
                        lock(&shared.jitter).push_packet(packet.ssrc, packet.sequence, samples);
                    } else {
                        // 10/30/40 ms block sizes are re-framed into 20 ms
                        // frames instead of being truncated or stretched.
                        let mut decoded = vec![0i16; payload_len];
                        let decoded_len = media.codec.decode(&packet.payload, &mut decoded);
                        if decoded_len == 0 {
                            continue;
                        }
                        let mut frames: Vec<(u16, [i16; FRAME_SAMPLES])> = Vec::new();
                        {
                            let mut reframe = lock(&shared.reframe);
                            reframe.begin(packet.ssrc, packet.sequence);
                            reframe.push(&decoded[..decoded_len]);
                            while let Some(frame) = reframe.next_frame() {
                                frames.push(frame);
                            }
                        }
                        if frames.is_empty() {
                            continue;
                        }
                        let mut jitter = lock(&shared.jitter);
                        for (sequence, samples) in frames {
                            jitter.push_packet(packet.ssrc, sequence, samples);
                        }
                    }
                    quality.record(packet.sequence, Instant::now());
                    shared.quality.store(quality.level(), Ordering::Relaxed);
                    shared
                        .last_rx_ms
                        .store(elapsed_ms(start), Ordering::Relaxed);
                    let rx = shared.rx_packets.fetch_add(1, Ordering::Relaxed) + 1;
                    if rx == 1 || (rx - 1) / 250 < rx / 250 {
                        shared.log_stats("live", packet.payload_type);
                    }
                }
                Err(error) => log::debug!("RTP receive: {error}"),
            }
        }
    });
}

fn emit_actions(
    actions: Vec<EngineAction>,
    transport: Transport,
    shared: &Shared,
    callbacks: &dyn CoreCallbacks,
    net_tx: &UnboundedSender<NetCommand>,
) {
    for action in actions {
        match action {
            EngineAction::Send {
                destination, bytes, ..
            } => {
                if !is_keepalive(&bytes) {
                    log::info!("SIP TX {} -> {destination}", first_line(&bytes));
                }
                let command = match transport {
                    Transport::Udp => NetCommand::Udp { bytes, destination },
                    Transport::Tcp => NetCommand::Tcp { bytes },
                };
                let _ = net_tx.send(command);
            }
            EngineAction::Registration { registered, reason } => {
                callbacks.on_registration_state(registered, &reason)
            }
            EngineAction::CallState {
                state,
                remote_uri,
                display_name,
                detail,
            } => callbacks.on_call_state(state as i32, &remote_uri, &display_name, &detail),
            EngineAction::MediaStarted {
                remote,
                codec,
                direction,
                dtmf_payload_type,
                sample_rate,
                early,
            } => {
                shared.set_media(ActiveMedia {
                    endpoint: remote,
                    codec,
                    dtmf_payload_type,
                    direction,
                    early,
                    learned: None,
                });
                callbacks.on_media_active(true, sample_rate);
            }
            EngineAction::MediaStopped => {
                shared.clear_media();
                callbacks.on_media_active(false, 8000);
            }
            EngineAction::Dtmf {
                code,
                duration_ms,
                payload_type,
            } => {
                shared.queue_dtmf(QueuedDtmf {
                    tone: crate::dtmf::DtmfTone {
                        code,
                        volume: 10,
                        duration_ms,
                    },
                    payload_type,
                });
            }
        }
    }
}

pub fn normalize_server(input: &str) -> Result<String, String> {
    let mut server = input.trim();
    if let Some(rest) = server
        .strip_prefix("sip:")
        .or_else(|| server.strip_prefix("sips:"))
        .or_else(|| server.strip_prefix("SIP:"))
        .or_else(|| server.strip_prefix("SIPS:"))
    {
        server = rest;
    }
    let server = server
        .split([';', '?', '/'])
        .next()
        .unwrap_or(server)
        .trim();
    if server.is_empty()
        || server.len() > 255
        || server
            .bytes()
            .any(|byte| byte.is_ascii_control() || matches!(byte, b' ' | b'<' | b'>' | b'"'))
    {
        return Err("invalid SIP server".to_string());
    }
    Ok(server.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_framed_tcp_messages() {
        let mut buffer = Vec::new();
        buffer.extend_from_slice(
            b"SIP/2.0 100 Trying\r\nCall-ID: a\r\nContent-Length: 0\r\n\r\nSIP/2.0 200 OK\r\nCall-ID: b\r\nContent-Length: 4\r\n\r\nbody",
        );
        let messages = drain_messages(&mut buffer);
        assert_eq!(messages.len(), 2);
        assert!(messages[1].ends_with(b"body"));
        assert!(buffer.is_empty());
    }

    #[test]
    fn waits_for_a_complete_tcp_message() {
        let mut buffer = b"SIP/2.0 200 OK\r\nContent-Length: 5\r\n\r\nbo".to_vec();
        assert!(drain_messages(&mut buffer).is_empty());
        assert!(!buffer.is_empty());
    }

    #[test]
    fn normalizes_server_input() {
        assert_eq!(
            normalize_server(" sip:example.com;transport=udp ").unwrap(),
            "example.com"
        );
        assert!(normalize_server("bad server").is_err());
    }

    #[test]
    fn reframes_ten_millisecond_payloads_into_one_frame() {
        let mut reframe = Reframe::default();
        reframe.begin(1, 100);
        reframe.push(&[1i16; 80]);
        assert!(reframe.next_frame().is_none());
        assert_eq!(reframe.residual.len(), 80);
        reframe.begin(1, 101);
        reframe.push(&[2i16; 80]);
        let (sequence, frame) = reframe.next_frame().expect("one frame");
        assert_eq!(sequence, 100);
        assert_eq!(frame[0], 1);
        assert_eq!(frame[FRAME_SAMPLES - 1], 2);
    }

    #[test]
    fn keeps_twenty_millisecond_payloads_whole() {
        let mut reframe = Reframe::default();
        reframe.begin(7, 42);
        reframe.push(&[9i16; FRAME_SAMPLES]);
        let (sequence, frame) = reframe.next_frame().expect("one frame");
        assert_eq!(sequence, 42);
        assert!(frame.iter().all(|sample| *sample == 9));
        assert!(reframe.next_frame().is_none());
    }

    #[test]
    fn splits_thirty_millisecond_payloads_without_dropping_samples() {
        let mut reframe = Reframe::default();
        reframe.begin(1, 10);
        reframe.push(&[1i16; 240]);
        let (first_sequence, first) = reframe.next_frame().expect("first frame");
        assert_eq!(first_sequence, 10);
        assert_eq!(first[0], 1);
        assert!(reframe.next_frame().is_none());
        assert_eq!(reframe.residual.len(), 80);

        reframe.begin(1, 11);
        reframe.push(&[2i16; 240]);
        let (second_sequence, second) = reframe.next_frame().expect("second frame");
        let (third_sequence, third) = reframe.next_frame().expect("third frame");
        assert_eq!(second_sequence, 11);
        assert_eq!(third_sequence, 12);
        assert_eq!(second[0], 1);
        assert_eq!(second[FRAME_SAMPLES - 1], 2);
        assert!(third.iter().all(|sample| *sample == 2));
    }

    #[test]
    fn reframe_drops_partial_frames_on_gap_and_ssrc_change() {
        let mut reframe = Reframe::default();
        reframe.begin(1, 10);
        reframe.push(&[1i16; 80]);
        reframe.begin(1, 20);
        assert!(reframe.residual.is_empty());
        reframe.push(&[2i16; FRAME_SAMPLES]);
        assert_eq!(reframe.next_frame().expect("frame").0, 20);

        let mut reframe = Reframe::default();
        reframe.begin(1, 5);
        reframe.push(&[3i16; FRAME_SAMPLES]);
        reframe.begin(2, 6);
        assert!(reframe.residual.is_empty());
        reframe.push(&[4i16; FRAME_SAMPLES]);
        assert_eq!(reframe.next_frame().expect("frame").0, 6);
    }

    #[test]
    fn early_to_confirmed_media_relearns_the_rtp_source() {
        let shared = Shared::new();
        let endpoint = RtpEndpoint {
            ip: "198.51.100.5".parse().unwrap(),
            port: 5000,
        };
        let media = |early| ActiveMedia {
            endpoint,
            codec: crate::codec::Codec::Pcma,
            dtmf_payload_type: None,
            direction: Direction::SendRecv,
            early,
            learned: None,
        };
        let source: SocketAddr = "203.0.113.9:62000".parse().unwrap();
        shared.set_media(media(true));
        shared.latch_source(source);
        assert_eq!(shared.media().unwrap().learned, Some(source));

        // The SDP endpoint is unchanged, but the call is now confirmed: drop
        // the learned source so an answer-time port switch is accepted.
        shared.set_media(media(false));
        assert_eq!(shared.media().unwrap().learned, None);
    }

    #[test]
    fn quality_window_grades_loss_and_jitter() {
        let base = Instant::now();
        let mut clean = QualityWindow::new();
        for sequence in 0..QUALITY_WINDOW_FRAMES as u16 {
            clean.record(
                sequence,
                base + Duration::from_millis(u64::from(sequence) * 20),
            );
        }
        assert_eq!(clean.level(), 4);

        let mut lossy = QualityWindow::new();
        for step in 0..QUALITY_WINDOW_FRAMES as u16 {
            lossy.record(step.wrapping_mul(2), base);
        }
        assert_eq!(lossy.level(), 1);

        let mut jittery = QualityWindow::new();
        for sequence in 0..QUALITY_WINDOW_FRAMES as u16 {
            let drift = if sequence % 2 == 0 { 0 } else { 120 };
            jittery.record(
                sequence,
                base + Duration::from_millis(u64::from(sequence) * 20 + drift),
            );
        }
        assert!(jittery.level() < 4, "jitter must not grade as excellent");
    }
}
