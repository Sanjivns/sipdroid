//! Transport-free SIP user agent engine.
//!
//! The tokio/JNI layer feeds datagrams in and sends the returned `Send` actions
//! out. All signaling decisions, timers and dialog state live here, so the same
//! code is exercised by unit tests without a socket or Android runtime.

use std::net::{IpAddr, SocketAddr};

use rand::Rng;

use crate::codec::{Codec, CodecPreference, CLOCK_RATE};
use crate::dtmf::DtmfTone;
use crate::rtp::RtpEndpoint;
use crate::sdp::{self, Direction, NegotiatedSdp, Sdp};
use crate::sip::{
    self, param, via_params, with_tag, Address, Challenge, DigestAuth, Method, SipMessage,
    StartLine,
};

const T1_MS: u64 = 500;
const T2_MS: u64 = 4_000;
const TRANSACTION_TIMEOUT_MS: u64 = 32_000;
/// Default registration lifetime; short so abandoned bindings expire quickly.
pub const DEFAULT_EXPIRES: u32 = 120;
const DEFAULT_USER_AGENT: &str = "Sipdroid/8.1 (rust)";
/// CRLF keepalive cadence that keeps a UDP NAT binding open while registered.
const REGISTRATION_KEEPALIVE_MS: u64 = 25_000;
/// Behind NAT, refresh the registration well before a router pinhole expires.
const NAT_REGISTRATION_REFRESH_MS: u64 = 90_000;
const KEEPALIVE_BYTES: &[u8] = b"\r\n\r\n";
const ALLOW: &str = "INVITE, ACK, CANCEL, BYE, OPTIONS";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Transport {
    Udp,
    Tcp,
}

impl Transport {
    pub fn as_str(self) -> &'static str {
        match self {
            Transport::Udp => "UDP",
            Transport::Tcp => "TCP",
        }
    }

    fn param(self) -> &'static str {
        match self {
            Transport::Udp => "udp",
            Transport::Tcp => "tcp",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum CallState {
    Idle = 0,
    Incoming = 1,
    Dialing = 2,
    Ringing = 3,
    Active = 4,
    Hold = 5,
}

#[derive(Debug, Clone)]
pub struct AccountConfig {
    pub username: String,
    pub password: String,
    /// SIP domain or IP used in URIs.
    pub server: String,
    /// Port used in URIs. The registrar/outbound-proxy socket is `registrar`.
    pub port: u16,
    pub transport: Transport,
    pub registrar: SocketAddr,
    /// Local SIP socket (also used to choose the SDP/RTP address).
    pub local: SocketAddr,
    /// Locally bound RTP port, filled in by the transport layer.
    pub rtp_port: u16,
    pub display_name: String,
    pub expires: u32,
    pub user_agent: String,
    pub codec_preference: CodecPreference,
    /// Opt-in STUN NAT discovery (default off; some NATs need server-side
    /// traversal instead of a discovered mapping).
    pub stun_enabled: bool,
    /// Send an RFC 3261 Contact:* / Expires:0 cleanup before the first
    /// REGISTER of a fresh configuration.
    pub clear_stale_bindings: bool,
}

impl AccountConfig {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        username: impl Into<String>,
        password: impl Into<String>,
        server: impl Into<String>,
        port: u16,
        transport: Transport,
        local: SocketAddr,
        registrar: SocketAddr,
    ) -> Self {
        let username = username.into();
        let display_name = username.clone();
        Self {
            username,
            password: password.into(),
            server: server.into(),
            port,
            transport,
            registrar,
            local,
            rtp_port: 0,
            display_name,
            expires: DEFAULT_EXPIRES,
            user_agent: DEFAULT_USER_AGENT.to_string(),
            codec_preference: CodecPreference::Auto,
            stun_enabled: false,
            clear_stale_bindings: true,
        }
    }

    pub fn with_rtp_port(mut self, rtp_port: u16) -> Self {
        self.rtp_port = rtp_port;
        self
    }

    pub fn with_display_name(mut self, display_name: impl Into<String>) -> Self {
        self.display_name = display_name.into();
        self
    }

    pub fn with_expires(mut self, expires: u32) -> Self {
        self.expires = expires;
        self
    }

    pub fn with_codec_preference(mut self, codec_preference: CodecPreference) -> Self {
        self.codec_preference = codec_preference;
        self
    }

    pub fn with_stun_enabled(mut self, stun_enabled: bool) -> Self {
        self.stun_enabled = stun_enabled;
        self
    }

    pub fn with_clear_stale_bindings(mut self, clear_stale_bindings: bool) -> Self {
        self.clear_stale_bindings = clear_stale_bindings;
        self
    }

    fn valid(&self) -> bool {
        !self.username.trim().is_empty()
            && !self.server.trim().is_empty()
            && self.registrar.port() != 0
            && self.local.port() != 0
            && !self.registrar.ip().is_unspecified()
            && !self.local.ip().is_unspecified()
            && sip::reject_controls(&self.username).is_ok()
            && sip::reject_controls(&self.server).is_ok()
            && sip::reject_controls(&self.display_name).is_ok()
            && sip::reject_controls(&self.user_agent).is_ok()
            && !self
                .username
                .chars()
                .any(|ch| matches!(ch, '<' | '>' | '"' | ' '))
            && !self
                .server
                .chars()
                .any(|ch| matches!(ch, '<' | '>' | '"' | ' '))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EngineAction {
    Send {
        destination: SocketAddr,
        transport: Transport,
        bytes: Vec<u8>,
    },
    Registration {
        registered: bool,
        reason: String,
    },
    CallState {
        state: CallState,
        remote_uri: String,
        display_name: String,
        detail: String,
    },
    MediaStarted {
        remote: RtpEndpoint,
        codec: Codec,
        direction: Direction,
        dtmf_payload_type: Option<u8>,
        sample_rate: u32,
        early: bool,
    },
    MediaStopped,
    Dtmf {
        code: u8,
        duration_ms: u16,
        payload_type: u8,
    },
}

#[derive(Debug, Clone)]
struct Transaction {
    call_id: String,
    cseq: u32,
    destination: SocketAddr,
    bytes: Vec<u8>,
    next_at: u64,
    interval: u64,
    deadline: u64,
}

impl Transaction {
    fn new(
        call_id: String,
        cseq: u32,
        _method: Method,
        destination: SocketAddr,
        bytes: Vec<u8>,
        now: u64,
    ) -> Self {
        Self {
            call_id,
            cseq,
            destination,
            bytes,
            next_at: now + T1_MS,
            interval: T1_MS,
            deadline: now + TRANSACTION_TIMEOUT_MS,
        }
    }
}

#[derive(Debug, Clone)]
struct Registration {
    started: bool,
    registered: bool,
    unregistering: bool,
    call_id: String,
    from_tag: String,
    cseq: u32,
    expires: u32,
    requested_expires: u32,
    refresh_at: Option<u64>,
    /// When the next automatic re-registration attempt is due after a
    /// timeout or transient failure.
    retry_at: Option<u64>,
    /// Number of consecutive failed attempts, used to pick the backoff step.
    retry_attempt: u8,
    /// When the next UDP NAT keepalive ping is due while registered.
    keepalive_at: Option<u64>,
    tx: Option<Transaction>,
    auth: DigestAuth,
    auth_attempts: u8,
    nat_contact: Option<SocketAddr>,
    /// True while the Contact:* / Expires:0 cleanup transaction is in flight.
    clearing: bool,
}

impl Registration {
    fn fresh(config: &AccountConfig) -> Self {
        Self {
            started: false,
            registered: false,
            unregistering: false,
            call_id: format!("{}@{}", random_hex(16), config.server),
            from_tag: random_tag(),
            cseq: 0,
            expires: config.expires,
            requested_expires: config.expires,
            refresh_at: None,
            retry_at: None,
            retry_attempt: 0,
            keepalive_at: None,
            tx: None,
            auth: DigestAuth::default(),
            auth_attempts: 0,
            nat_contact: None,
            clearing: false,
        }
    }
}

#[derive(Debug, Clone)]
struct Media {
    endpoint: RtpEndpoint,
    codec: Codec,
    dtmf_payload_type: Option<u8>,
    direction: Direction,
    early: bool,
}

#[derive(Debug, Clone)]
struct Call {
    outgoing: bool,
    state: CallState,
    call_id: String,
    local_tag: String,
    remote_tag: String,
    remote_uri: String,
    display_name: String,
    contact_uri: String,
    dest: SocketAddr,
    invite_cseq: u32,
    remote_invite_cseq: u32,
    next_cseq: u32,
    invite_branch: String,
    invite_uri: String,
    tx: Option<Transaction>,
    auth: DigestAuth,
    auth_attempts: u8,
    media: Option<Media>,
    offer: Option<Sdp>,
    original_invite: Option<SipMessage>,
    last_response: Option<SipMessage>,
    local_held: bool,
    remote_held: bool,
    pending_hold: Option<bool>,
    awaiting_ack: bool,
}

impl Call {
    fn effective_state(&self) -> CallState {
        if self.local_held || self.remote_held {
            CallState::Hold
        } else {
            CallState::Active
        }
    }
}

pub struct SipEngine {
    config: AccountConfig,
    registration: Registration,
    call: Option<Call>,
    dangling: Option<Call>,
    bye: Option<Transaction>,
}

impl SipEngine {
    pub fn new(config: AccountConfig) -> Self {
        let registration = Registration::fresh(&config);
        Self {
            config,
            registration,
            call: None,
            dangling: None,
            bye: None,
        }
    }

    pub fn config(&self) -> &AccountConfig {
        &self.config
    }

    pub fn set_codec_preference(&mut self, preference: CodecPreference) {
        self.config.codec_preference = preference;
    }

    /// Records the STUN-discovered public mapping so the first `REGISTER`
    /// advertises the real address instead of the RFC1918 LAN address.
    pub fn set_nat_contact(&mut self, addr: SocketAddr) {
        self.registration.nat_contact = Some(addr);
    }

    pub fn is_registered(&self) -> bool {
        self.registration.registered
    }

    pub fn call_state(&self) -> CallState {
        self.call
            .as_ref()
            .map(|call| call.state)
            .unwrap_or(CallState::Idle)
    }

    /// Starts a fresh registration transaction. Returns an offline
    /// registration callback when the account is incomplete.
    pub fn register(&mut self, now_ms: u64) -> Vec<EngineAction> {
        if !self.config.valid() {
            self.registration.registered = false;
            return vec![registration_action(false, "Not configured")];
        }
        let nat_contact = self.registration.nat_contact;
        let clear = self.config.clear_stale_bindings;
        self.registration = Registration::fresh(&self.config);
        self.registration.nat_contact = nat_contact;
        self.registration.started = true;
        let mut actions = vec![registration_action(false, "Registering")];
        if clear {
            actions.extend(self.send_stale_clear(now_ms, None));
        } else {
            actions.extend(self.send_registration(now_ms, self.config.expires, None));
        }
        actions
    }

    /// Sends an authenticated de-registration and forgets the binding locally.
    pub fn unregister(&mut self, now_ms: u64) -> Vec<EngineAction> {
        if !self.registration.started && !self.registration.registered {
            return Vec::new();
        }
        let mut actions = Vec::new();
        let was_registered = self.registration.registered;
        if self.config.valid() {
            // Keep the transaction alive so a 401/407 challenge can be
            // answered and retried with Expires: 0.
            self.registration.unregistering = true;
            self.registration.clearing = false;
            self.registration.registered = false;
            self.registration.refresh_at = None;
            self.registration.retry_at = None;
            self.registration.retry_attempt = 0;
            self.registration.keepalive_at = None;
            self.registration.auth_attempts = 0;
            actions.extend(self.send_registration(now_ms, 0, None));
        } else {
            self.registration.started = false;
            self.registration.registered = false;
            self.registration.unregistering = false;
            self.registration.refresh_at = None;
            self.registration.retry_at = None;
            self.registration.retry_attempt = 0;
            self.registration.keepalive_at = None;
            self.registration.tx = None;
        }
        if was_registered {
            actions.push(registration_action(false, "Unregistered"));
        }
        actions
    }

    /// Re-registers immediately with a new Call-ID after a network change.
    pub fn on_network_changed(&mut self, now_ms: u64) -> Vec<EngineAction> {
        let was_registered = self.registration.registered;
        let nat_contact = self.registration.nat_contact;
        let clear = self.config.clear_stale_bindings;
        self.registration = Registration::fresh(&self.config);
        self.registration.nat_contact = nat_contact;
        self.registration.started = true;
        let mut actions = Vec::new();
        if was_registered {
            actions.push(registration_action(false, "Network changed"));
        }
        if !self.config.valid() {
            actions.push(registration_action(false, "Not configured"));
            return actions;
        }
        if clear {
            actions.extend(self.send_stale_clear(now_ms, None));
        } else {
            actions.extend(self.send_registration(now_ms, self.config.expires, None));
        }
        actions
    }

    pub fn place_call(&mut self, target: &str, now_ms: u64) -> Option<Vec<EngineAction>> {
        if self.call.is_some() || !self.registration.registered || !self.config.valid() {
            return None;
        }
        if self.config.rtp_port == 0 {
            return None;
        }
        let target_uri = self.resolve_target(target)?;
        let local_tag = random_tag();
        let branch = new_branch();
        let call_id = format!("{}@{}", random_hex(16), self.config.server);
        let display_name = display_from_target(target);
        let call = Call {
            outgoing: true,
            state: CallState::Dialing,
            call_id: call_id.clone(),
            local_tag,
            remote_tag: String::new(),
            remote_uri: target_uri.clone(),
            display_name: display_name.clone(),
            contact_uri: String::new(),
            dest: self.config.registrar,
            invite_cseq: 1,
            remote_invite_cseq: 0,
            next_cseq: 2,
            invite_branch: branch.clone(),
            invite_uri: target_uri.clone(),
            tx: None,
            auth: DigestAuth::default(),
            auth_attempts: 0,
            media: None,
            offer: None,
            original_invite: None,
            last_response: None,
            local_held: false,
            remote_held: false,
            pending_hold: None,
            awaiting_ack: false,
        };
        let message = self.build_invite(&call, 1, &branch, Direction::SendRecv, None);
        let tx = Transaction::new(
            call_id,
            1,
            Method::Invite,
            self.config.registrar,
            message.to_bytes(),
            now_ms,
        );
        let mut actions = vec![call_state_action(&call, "Calling")];
        actions.push(EngineAction::Send {
            destination: self.config.registrar,
            transport: self.config.transport,
            bytes: message.to_bytes(),
        });
        let mut call = call;
        call.tx = Some(tx);
        self.call = Some(call);
        Some(actions)
    }

    pub fn answer_call(&mut self) -> Vec<EngineAction> {
        let Some(call) = self.call.as_ref() else {
            return Vec::new();
        };
        if call.outgoing || call.state != CallState::Incoming {
            return Vec::new();
        }
        let Some(original) = call.original_invite.clone() else {
            return Vec::new();
        };
        // `Some` for a normal offer/answer INVITE: negotiate and put the answer
        // in the 200 OK. `None` for a late-offer INVITE: our 200 OK carries the
        // offer and the remote's answer arrives later in the ACK.
        let (body, media) = match call.offer.clone() {
            Some(offer) => {
                let Some(negotiated) = self.negotiate_sdp(&offer, Some(call.dest.ip())) else {
                    return Vec::new();
                };
                let local_direction = negotiated.direction.flip();
                let answer = sdp::build_answer(
                    self.local_rtp(),
                    random_u64(),
                    negotiated.codec,
                    negotiated.dtmf_payload_type,
                    local_direction,
                );
                (
                    Some(("application/sdp", answer)),
                    media_from_negotiated(negotiated, local_direction, call.dest.ip(), false),
                )
            }
            None => (
                Some(("application/sdp", self.build_offer_sdp(Direction::SendRecv))),
                None,
            ),
        };
        let response = self.build_response(&original, 200, "OK", Some(&call.local_tag), body);
        let destination = call.dest;
        let response_bytes = response.to_bytes();
        let Some(mut call) = self.call.take() else {
            return Vec::new();
        };
        call.state = CallState::Active;
        call.media = media;
        call.awaiting_ack = true;
        call.offer = None;
        call.last_response = Some(response);
        let mut actions = vec![
            EngineAction::Send {
                destination,
                transport: self.config.transport,
                bytes: response_bytes,
            },
            call_state_action(&call, "Connected"),
        ];
        if let Some(media) = &call.media {
            actions.push(media_action(media));
        }
        self.call = Some(call);
        actions
    }

    pub fn hangup_call(&mut self, now_ms: u64) -> Vec<EngineAction> {
        let Some(call) = self.call.as_ref() else {
            return Vec::new();
        };
        let mut actions = Vec::new();
        if call.outgoing && matches!(call.state, CallState::Dialing | CallState::Ringing) {
            let Some(call) = self.call.take() else {
                return actions;
            };
            let cancel = self.build_cancel(&call, &call.invite_branch);
            actions.push(EngineAction::Send {
                destination: call.dest,
                transport: self.config.transport,
                bytes: cancel.to_bytes(),
            });
            actions.extend(self.end_call_actions(&call, "Call canceled"));
            self.dangling = Some(call);
            return actions;
        }

        if !call.outgoing && call.state == CallState::Incoming {
            if let Some(original) = call.original_invite.as_ref() {
                let decline =
                    self.build_response(original, 603, "Decline", Some(&call.local_tag), None);
                actions.push(EngineAction::Send {
                    destination: call.dest,
                    transport: self.config.transport,
                    bytes: decline.to_bytes(),
                });
            }
            let call = self.call.take().expect("call exists");
            actions.extend(self.end_call_actions(&call, "Declined"));
            return actions;
        }

        let call = self.call.take().expect("call exists");
        let bye = self.build_bye(&call, call.next_cseq, &new_branch());
        let dest = call.dest;
        let call_id = call.call_id.clone();
        let cseq = call.next_cseq;
        actions.push(EngineAction::Send {
            destination: dest,
            transport: self.config.transport,
            bytes: bye.to_bytes(),
        });
        actions.extend(self.end_call_actions(&call, "Call ended"));
        self.bye = Some(Transaction::new(
            call_id,
            cseq,
            Method::Bye,
            dest,
            bye.to_bytes(),
            now_ms,
        ));
        actions
    }

    pub fn set_held(&mut self, held: bool, now_ms: u64) -> Vec<EngineAction> {
        let Some(call) = self.call.as_ref() else {
            return Vec::new();
        };
        if call.pending_hold.is_some() {
            return Vec::new();
        }
        if held && call.state != CallState::Active {
            return Vec::new();
        }
        if !held && !call.local_held {
            return Vec::new();
        }
        if call.media.is_none() {
            return Vec::new();
        }
        let direction = if held {
            Direction::SendOnly
        } else {
            Direction::SendRecv
        };
        let cseq = call.next_cseq;
        let branch = new_branch();
        let dest = call.dest;
        let mut call = self.call.take().expect("call exists");
        call.pending_hold = Some(held);
        call.invite_cseq = cseq;
        call.invite_branch = branch.clone();
        call.next_cseq = cseq.saturating_add(1);
        let message = self.build_reinvite(&call, cseq, &branch, direction, None);
        call.invite_uri = message.request_uri().unwrap_or_default().to_string();
        call.tx = Some(Transaction::new(
            call.call_id.clone(),
            cseq,
            Method::Invite,
            dest,
            message.to_bytes(),
            now_ms,
        ));
        self.call = Some(call);
        vec![EngineAction::Send {
            destination: dest,
            transport: self.config.transport,
            bytes: message.to_bytes(),
        }]
    }

    pub fn send_dtmf(&mut self, digit: char) -> Option<EngineAction> {
        let call = self.call.as_ref()?;
        if call.state != CallState::Active {
            return None;
        }
        let media = call.media.as_ref()?;
        let payload_type = media.dtmf_payload_type?;
        let tone = DtmfTone::digit(digit)?;
        Some(EngineAction::Dtmf {
            code: tone.code,
            duration_ms: tone.duration_ms,
            payload_type,
        })
    }

    pub fn handle_message(
        &mut self,
        message: SipMessage,
        source: SocketAddr,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        match message.start.clone() {
            StartLine::Response { code, reason } => {
                self.handle_response(message, code, &reason, source, now_ms)
            }
            StartLine::Request { .. } => self.handle_request(message, source),
        }
    }

    pub fn handle_datagram(
        &mut self,
        data: &[u8],
        source: SocketAddr,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        // CRLF keepalives (RFC 5626) are not SIP messages; ignore them quietly.
        if is_keepalive(data) {
            return Vec::new();
        }
        match SipMessage::parse(data) {
            Ok(message) => {
                log_rx(&message, source);
                self.handle_message(message, source, now_ms)
            }
            Err(error) => {
                log::warn!(
                    "SIP RX parse error from {source} ({}B): {error}",
                    data.len()
                );
                Vec::new()
            }
        }
    }

    pub fn tick(&mut self, now_ms: u64) -> Vec<EngineAction> {
        let mut actions = Vec::new();

        let mut registration_timeout = false;
        if let Some(transaction) = &mut self.registration.tx {
            if now_ms >= transaction.deadline {
                registration_timeout = true;
            } else if now_ms >= transaction.next_at {
                actions.push(transaction_send(transaction, self.config.transport));
                transaction.next_at = now_ms + transaction.interval;
                transaction.interval = (transaction.interval * 2).min(T2_MS);
            }
        }
        if registration_timeout {
            self.registration.tx = None;
            self.registration.refresh_at = None;
            self.registration.clearing = false;
            if self.registration.unregistering {
                self.registration.unregistering = false;
                self.registration.started = false;
            } else {
                if self.registration.registered {
                    self.registration.registered = false;
                }
                self.registration.keepalive_at = None;
                actions.extend(self.schedule_registration_retry(now_ms, "Registration timeout"));
            }
        }

        if !self.registration.registered
            && !self.registration.unregistering
            && self.registration.started
            && self.registration.tx.is_none()
            && self
                .registration
                .retry_at
                .map(|deadline| now_ms >= deadline)
                .unwrap_or(false)
        {
            self.registration.retry_at = None;
            actions.extend(self.send_registration(now_ms, self.config.expires, None));
        }

        if self.registration.registered
            && self.registration.tx.is_none()
            && self
                .registration
                .refresh_at
                .map(|deadline| now_ms >= deadline)
                .unwrap_or(false)
        {
            self.registration.refresh_at = None;
            actions.extend(self.send_registration(now_ms, self.registration.expires, None));
        }

        // A UDP NAT binding can expire in 30-60 s, so keep it warm with a
        // CRLF ping well inside that window while registered.
        if self.registration.registered
            && self.registration.tx.is_none()
            && self.config.transport == Transport::Udp
            && self
                .registration
                .keepalive_at
                .map(|deadline| now_ms >= deadline)
                .unwrap_or(true)
        {
            self.registration.keepalive_at = Some(now_ms.saturating_add(REGISTRATION_KEEPALIVE_MS));
            actions.push(EngineAction::Send {
                destination: self.config.registrar,
                transport: Transport::Udp,
                bytes: KEEPALIVE_BYTES.to_vec(),
            });
        }

        let mut invite_timeout = false;
        if let Some(call) = &mut self.call {
            if let Some(transaction) = &mut call.tx {
                if now_ms >= transaction.deadline {
                    invite_timeout = true;
                } else if now_ms >= transaction.next_at {
                    actions.push(transaction_send(transaction, self.config.transport));
                    transaction.next_at = now_ms + transaction.interval;
                    transaction.interval = (transaction.interval * 2).min(T2_MS);
                }
            }
        }
        if invite_timeout {
            if let Some(call) = &mut self.call {
                call.tx = None;
                if call.pending_hold.is_some() {
                    call.pending_hold = None;
                } else if matches!(call.state, CallState::Dialing | CallState::Ringing) {
                    // Timer B: the call could not be established.
                    let call = self.call.take().expect("call exists");
                    actions.push(EngineAction::Send {
                        destination: call.dest,
                        transport: self.config.transport,
                        bytes: self.build_cancel(&call, &call.invite_branch).to_bytes(),
                    });
                    actions.extend(self.end_call_actions(&call, "No response"));
                    self.dangling = Some(call);
                }
            }
        }

        if let Some(transaction) = &mut self.bye {
            if now_ms >= transaction.deadline {
                self.bye = None;
            } else if now_ms >= transaction.next_at {
                actions.push(transaction_send(transaction, self.config.transport));
                transaction.next_at = now_ms + transaction.interval;
                transaction.interval = (transaction.interval * 2).min(T2_MS);
            }
        }

        actions
    }

    /// RFC 3261 §10.2.2: remove every binding for this AOR before adding ours.
    /// Any final response (including 400/403 from servers that reject it) is
    /// treated as "cleanup attempted", and the normal REGISTER follows.
    fn send_stale_clear(
        &mut self,
        now_ms: u64,
        auth: Option<(String, String)>,
    ) -> Vec<EngineAction> {
        let branch = new_branch();
        self.registration.cseq = self.registration.cseq.saturating_add(1);
        let cseq = self.registration.cseq;
        let call_id = self.registration.call_id.clone();
        let from_tag = self.registration.from_tag.clone();
        let message = self.build_stale_clear(cseq, &branch, auth.as_ref(), &call_id, &from_tag);
        log::info!("SIP TX REGISTER (clear stale bindings) cseq={cseq} Contact=* Expires=0");
        let bytes = message.to_bytes();
        let destination = self.config.registrar;
        self.registration.requested_expires = 0;
        self.registration.clearing = true;
        self.registration.tx = Some(Transaction::new(
            call_id,
            cseq,
            Method::Register,
            destination,
            bytes.clone(),
            now_ms,
        ));
        vec![EngineAction::Send {
            destination,
            transport: self.config.transport,
            bytes,
        }]
    }

    fn send_registration(
        &mut self,
        now_ms: u64,
        expires: u32,
        auth: Option<(String, String)>,
    ) -> Vec<EngineAction> {
        let branch = new_branch();
        self.registration.cseq = self.registration.cseq.saturating_add(1);
        let cseq = self.registration.cseq;
        let call_id = self.registration.call_id.clone();
        let from_tag = self.registration.from_tag.clone();
        let message =
            self.build_register(cseq, &branch, expires, auth.as_ref(), &call_id, &from_tag);
        log::info!(
            "SIP TX REGISTER cseq={cseq} expires={expires} Contact={}",
            message.header("Contact").unwrap_or("-"),
        );
        let bytes = message.to_bytes();
        let destination = self.config.registrar;
        self.registration.refresh_at = None;
        self.registration.requested_expires = expires;
        self.registration.tx = Some(Transaction::new(
            call_id,
            cseq,
            Method::Register,
            destination,
            bytes.clone(),
            now_ms,
        ));
        vec![EngineAction::Send {
            destination,
            transport: self.config.transport,
            bytes,
        }]
    }

    /// Schedules the next automatic re-registration and reports the current
    /// failure to the UI; the backoff grows with each consecutive attempt.
    fn schedule_registration_retry(&mut self, now_ms: u64, reason: &str) -> Vec<EngineAction> {
        let delay = registration_retry_delay_ms(self.registration.retry_attempt);
        self.registration.retry_attempt = self.registration.retry_attempt.saturating_add(1);
        self.registration.retry_at = Some(now_ms.saturating_add(delay));
        self.registration.keepalive_at = None;
        self.registration.clearing = false;
        vec![registration_action(false, reason)]
    }

    fn handle_response(
        &mut self,
        message: SipMessage,
        code: u16,
        reason: &str,
        source: SocketAddr,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        let Some(cseq) = message.cseq() else {
            return Vec::new();
        };
        let Some(call_id) = message.call_id().map(str::to_string) else {
            return Vec::new();
        };

        if cseq.method == Method::Register {
            if self
                .registration
                .tx
                .as_ref()
                .map(|transaction| {
                    transaction.call_id == call_id && transaction.cseq == cseq.number
                })
                .unwrap_or(false)
            {
                return self.handle_registration_response(message, code, reason, now_ms);
            }
            return Vec::new();
        }

        if cseq.method == Method::Invite {
            if let Some(call) = &self.call {
                if call.call_id == call_id && call.invite_cseq == cseq.number {
                    return self.handle_invite_response(message, code, reason, source, now_ms);
                }
            }
            if let Some(call) = &self.dangling {
                if call.call_id == call_id && call.invite_cseq == cseq.number {
                    return self.handle_dangling_response(message, code, source);
                }
            }
            return Vec::new();
        }

        if cseq.method == Method::Bye {
            if self
                .bye
                .as_ref()
                .map(|transaction| {
                    transaction.call_id == call_id && transaction.cseq == cseq.number
                })
                .unwrap_or(false)
            {
                self.bye = None;
            }
            return Vec::new();
        }

        Vec::new()
    }

    fn handle_registration_response(
        &mut self,
        message: SipMessage,
        code: u16,
        reason: &str,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        if self.registration.tx.is_none() {
            return Vec::new();
        }
        if code < 200 {
            return Vec::new();
        }
        if code == 401 || code == 407 {
            return self.retry_registration_auth(&message, code, now_ms);
        }
        self.registration.tx = None;

        if self.registration.clearing {
            self.registration.clearing = false;
            self.registration.auth_attempts = 0;
            if (200..300).contains(&code) {
                log::info!(
                    "SIP REGISTER 200 OK (clear) Contacts=[{}]",
                    message.headers("Contact").join(", ")
                );
            } else {
                log::info!("SIP REGISTER cleanup rejected ({code} {reason}); registering normally");
            }
            // The cleanup only needs to be attempted; the normal registration
            // goes out regardless of whether the server supports Contact: *.
            return self.send_registration(now_ms, self.config.expires, None);
        }

        if (200..300).contains(&code) {
            if self.registration.unregistering {
                self.registration.unregistering = false;
                self.registration.started = false;
                self.registration.registered = false;
                self.registration.refresh_at = None;
                self.registration.retry_at = None;
                self.registration.retry_attempt = 0;
                self.registration.keepalive_at = None;
                return Vec::new();
            }
            self.registration.registered = true;
            self.registration.auth_attempts = 0;
            self.registration.retry_at = None;
            self.registration.retry_attempt = 0;
            log::info!(
                "SIP REGISTER 200 OK Contact={} Contacts=[{}] Expires={}",
                message.header("Contact").unwrap_or("-"),
                message.headers("Contact").join(", "),
                message.header("Expires").unwrap_or("-"),
            );
            self.learn_nat_contact(&message);
            let expires = registration_expires(&message, self.config.expires);
            if expires == 0 {
                self.registration.registered = false;
                self.registration.refresh_at = None;
                self.registration.keepalive_at = None;
                return vec![registration_action(false, "Expired")];
            }
            self.registration.expires = expires;
            // Behind NAT, re-REGISTER every NAT_REGISTRATION_REFRESH_MS so both
            // the router pinhole and the registrar binding stay fresh for
            // incoming calls; otherwise refresh at 80% of the granted expiry.
            let refresh_ms = if self.behind_nat() {
                (u64::from(expires) * 800).min(NAT_REGISTRATION_REFRESH_MS)
            } else {
                u64::from(expires) * 800
            };
            self.registration.refresh_at = Some(now_ms.saturating_add(refresh_ms));
            self.registration.keepalive_at = Some(now_ms.saturating_add(REGISTRATION_KEEPALIVE_MS));
            return vec![registration_action(true, "OK")];
        }

        self.registration.registered = false;
        self.registration.refresh_at = None;
        self.registration.keepalive_at = None;
        self.registration.auth_attempts = 0;
        if self.registration.unregistering {
            self.registration.unregistering = false;
            self.registration.started = false;
            self.registration.retry_at = None;
            self.registration.retry_attempt = 0;
            return Vec::new();
        }
        let reason = registration_failure_reason(code, reason);
        if registration_retryable(code) {
            return self.schedule_registration_retry(now_ms, &reason);
        }
        self.registration.retry_at = None;
        self.registration.retry_attempt = 0;
        vec![registration_action(false, &reason)]
    }

    fn retry_registration_auth(
        &mut self,
        message: &SipMessage,
        code: u16,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        if self.registration.auth_attempts >= 2 {
            return self.registration_auth_failure("Authentication failed", now_ms);
        }
        let header_name = if code == 407 {
            "Proxy-Authenticate"
        } else {
            "WWW-Authenticate"
        };
        let Some(challenge) = message.header(header_name).and_then(Challenge::parse) else {
            return self.registration_auth_failure("Invalid challenge", now_ms);
        };
        let uri = self.server_uri();
        let Some(authorization) = self.registration.auth.response(
            &challenge,
            "REGISTER",
            &uri,
            &self.config.username,
            &self.config.password,
        ) else {
            return self.registration_auth_failure("Unsupported authentication", now_ms);
        };
        self.registration.auth_attempts += 1;
        let auth_name = if code == 407 {
            "Proxy-Authorization"
        } else {
            "Authorization"
        };
        let auth = Some((auth_name.to_string(), authorization));
        if self.registration.clearing {
            self.send_stale_clear(now_ms, auth)
        } else {
            self.send_registration(now_ms, self.registration.requested_expires, auth)
        }
    }

    fn registration_auth_failure(&mut self, reason: &str, now_ms: u64) -> Vec<EngineAction> {
        self.registration.tx = None;
        if self.registration.clearing {
            // A cleanup that cannot authenticate must not block the real
            // registration; the normal REGISTER gets its own auth challenge.
            self.registration.clearing = false;
            self.registration.auth_attempts = 0;
            return self.send_registration(now_ms, self.config.expires, None);
        }
        self.registration.registered = false;
        self.registration.refresh_at = None;
        self.registration.retry_at = None;
        self.registration.retry_attempt = 0;
        self.registration.keepalive_at = None;
        if self.registration.unregistering {
            self.registration.unregistering = false;
            self.registration.started = false;
            return Vec::new();
        }
        vec![registration_action(false, reason)]
    }

    fn handle_invite_response(
        &mut self,
        message: SipMessage,
        code: u16,
        reason: &str,
        source: SocketAddr,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        let mut actions = Vec::new();
        if let Some(call) = &mut self.call {
            call.dest = source;
            if code < 200 {
                // Timer A stops on the first provisional response, but Timer B
                // (final response timeout) still runs.
                if let Some(transaction) = &mut call.tx {
                    transaction.next_at = u64::MAX;
                }
            } else {
                call.tx = None;
            }
        }

        if (100..200).contains(&code) {
            self.absorb_provisional(&message);
            let mut actions = Vec::new();
            let Some(call) = self.call.as_ref() else {
                return actions;
            };
            if (code == 180 || code == 183) && call.state == CallState::Dialing {
                if let Some(call) = &mut self.call {
                    call.state = CallState::Ringing;
                    actions.push(call_state_action(call, "Ringing"));
                }
            }
            if code == 183 && sdp_content(&message) {
                let text = message.body_string();
                if let Ok(offer) = Sdp::parse(&text) {
                    if let Some(negotiated) = self.negotiate_sdp(&offer, Some(source.ip())) {
                        let direction = negotiated.direction.flip();
                        let media = media_from_negotiated(negotiated, direction, source.ip(), true);
                        if let Some(call) = &mut self.call {
                            call.media = media.clone();
                        }
                        if let Some(media) = media {
                            actions.push(media_action(&media));
                        }
                    }
                }
            }
            return actions;
        }

        if code == 401 || code == 407 {
            return self.retry_invite_auth(message, code, source, now_ms);
        }

        if (200..300).contains(&code) {
            let pending_hold = self.call.as_ref().and_then(|call| call.pending_hold);
            // The final Contact/To override provisional ones before ACK.
            self.absorb_dialog_headers(&message);
            let Some(call) = self.call.as_ref() else {
                return actions;
            };
            let ack = self.build_ack_2xx(call, &new_branch());
            actions.push(EngineAction::Send {
                destination: call.dest,
                transport: self.config.transport,
                bytes: ack.to_bytes(),
            });

            let negotiated = if sdp_content(&message) {
                Sdp::parse(&message.body_string())
                    .ok()
                    .and_then(|sdp| self.negotiate_sdp(&sdp, Some(source.ip())))
            } else {
                None
            };
            let mut new_media = None;
            if let Some(negotiated) = negotiated {
                let direction = negotiated.direction.flip();
                new_media = media_from_negotiated(negotiated, direction, source.ip(), false);
            }

            if pending_hold.is_some() {
                let Some(call) = self.call.as_mut() else {
                    return actions;
                };
                let wanted = call.pending_hold.take().unwrap_or(false);
                call.local_held = wanted;
                call.auth_attempts = 0;
                if let Some(media) = new_media {
                    call.media = Some(media);
                }
                if let Some(media) = &mut call.media {
                    media.direction = if wanted {
                        Direction::SendOnly
                    } else {
                        Direction::SendRecv
                    };
                    media.early = false;
                }
                call.state = call.effective_state();
                actions.push(call_state_action(
                    call,
                    if call.state == CallState::Hold {
                        "On hold"
                    } else {
                        "Connected"
                    },
                ));
                if let Some(media) = &call.media {
                    actions.push(media_action(media));
                }
                return actions;
            }

            // Initial INVITE completing. If the final response carries no SDP,
            // reuse an early-media session from 183.
            let early_media = self
                .call
                .as_ref()
                .and_then(|call| call.media.clone())
                .filter(|media| media.early);
            if new_media.is_none() {
                new_media = early_media;
            }
            let Some(mut new_media) = new_media else {
                let Some(call) = self.call.as_ref() else {
                    return actions;
                };
                let bye = self.build_bye(call, call.next_cseq, &new_branch());
                actions.push(EngineAction::Send {
                    destination: call.dest,
                    transport: self.config.transport,
                    bytes: bye.to_bytes(),
                });
                let call = self.call.take().expect("call exists");
                actions.extend(self.end_call_actions(&call, "No media"));
                return actions;
            };
            new_media.early = false;
            let Some(call) = self.call.as_mut() else {
                return actions;
            };
            call.remote_held = matches!(
                new_media.direction,
                Direction::RecvOnly | Direction::Inactive
            );
            call.media = Some(Media {
                early: false,
                ..new_media.clone()
            });
            call.state = call.effective_state();
            call.auth_attempts = 0;
            actions.push(call_state_action(call, active_detail(call)));
            actions.push(media_action(&new_media));
            return actions;
        }

        // Final non-2xx response: ACK is mandatory, then classify the failure.
        let Some(call) = self.call.as_ref() else {
            return actions;
        };
        let ack = self.build_ack_non_2xx(call, &message);
        actions.push(EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: ack.to_bytes(),
        });
        if call.pending_hold.is_some() {
            let Some(call) = self.call.as_mut() else {
                return actions;
            };
            let was_hold = call.pending_hold.take().unwrap_or(false);
            call.state = call.effective_state();
            actions.push(call_state_action(
                call,
                if was_hold {
                    "Hold failed"
                } else {
                    "Resume failed"
                },
            ));
            return actions;
        }
        let call = self.call.take().expect("call exists");
        actions.extend(self.end_call_actions(&call, &call_failure_reason(code, reason)));
        actions
    }

    fn retry_invite_auth(
        &mut self,
        message: SipMessage,
        code: u16,
        source: SocketAddr,
        now_ms: u64,
    ) -> Vec<EngineAction> {
        let Some((is_reinvite, retry_destination, auth_attempts)) =
            self.call.as_ref().map(|call| {
                let is_reinvite = matches!(call.state, CallState::Active | CallState::Hold)
                    || call.pending_hold.is_some();
                (
                    is_reinvite,
                    if is_reinvite {
                        call.dest
                    } else {
                        self.config.registrar
                    },
                    call.auth_attempts,
                )
            })
        else {
            return Vec::new();
        };
        let Some(ack) = self
            .call
            .as_ref()
            .map(|call| self.build_ack_non_2xx(call, &message))
        else {
            return Vec::new();
        };
        let mut actions = vec![EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: ack.to_bytes(),
        }];
        if auth_attempts >= 2 {
            if is_reinvite {
                actions.extend(self.reinvite_auth_failed("Authentication failed"));
            } else {
                let call = self.call.take().expect("call exists");
                actions.extend(self.end_call_actions(&call, "Authentication failed"));
            }
            return actions;
        }
        let header_name = if code == 407 {
            "Proxy-Authenticate"
        } else {
            "WWW-Authenticate"
        };
        let Some(challenge) = message.header(header_name).and_then(Challenge::parse) else {
            if is_reinvite {
                actions.extend(self.reinvite_auth_failed("Invalid challenge"));
            } else {
                let call = self.call.take().expect("call exists");
                actions.extend(self.end_call_actions(&call, "Invalid challenge"));
            }
            return actions;
        };
        let Some(mut call) = self.call.take() else {
            return actions;
        };
        let uri = call.invite_uri.clone();
        let Some(authorization) = call.auth.response(
            &challenge,
            "INVITE",
            &uri,
            &self.config.username,
            &self.config.password,
        ) else {
            if is_reinvite {
                self.call = Some(call);
                actions.extend(self.reinvite_auth_failed("Unsupported authentication"));
            } else {
                actions.extend(self.end_call_actions(&call, "Unsupported authentication"));
            }
            return actions;
        };
        call.auth_attempts += 1;
        let auth_name = if code == 407 {
            "Proxy-Authorization"
        } else {
            "Authorization"
        };
        let cseq = call.next_cseq;
        call.next_cseq = cseq.saturating_add(1);
        call.invite_cseq = cseq;
        call.invite_branch = new_branch();
        let branch = call.invite_branch.clone();
        let direction = if call.pending_hold == Some(true) {
            Direction::SendOnly
        } else {
            Direction::SendRecv
        };
        let invite = if is_reinvite {
            self.build_reinvite(
                &call,
                cseq,
                &branch,
                direction,
                Some((auth_name.to_string(), authorization)),
            )
        } else {
            self.build_invite(
                &call,
                cseq,
                &branch,
                direction,
                Some((auth_name.to_string(), authorization)),
            )
        };
        call.invite_uri = invite.request_uri().unwrap_or_default().to_string();
        call.tx = Some(Transaction::new(
            call.call_id.clone(),
            cseq,
            Method::Invite,
            retry_destination,
            invite.to_bytes(),
            now_ms,
        ));
        actions.push(EngineAction::Send {
            destination: retry_destination,
            transport: self.config.transport,
            bytes: invite.to_bytes(),
        });
        self.call = Some(call);
        actions
    }

    fn reinvite_auth_failed(&mut self, detail: &str) -> Vec<EngineAction> {
        let Some(call) = self.call.as_mut() else {
            return Vec::new();
        };
        call.pending_hold = None;
        call.state = call.effective_state();
        vec![call_state_action(call, detail)]
    }

    fn handle_dangling_response(
        &mut self,
        message: SipMessage,
        code: u16,
        source: SocketAddr,
    ) -> Vec<EngineAction> {
        let Some(mut call) = self.dangling.take() else {
            return Vec::new();
        };
        if code < 200 {
            self.dangling = Some(call);
            return Vec::new();
        }
        call.dest = source;
        let mut actions = Vec::new();
        if (200..300).contains(&code) {
            if let Some(tag) = message
                .header("To")
                .and_then(|value| Address::parse(value).ok())
                .and_then(|address| address.tag().map(str::to_string))
            {
                call.remote_tag = tag;
            }
            if let Some(contact) = message
                .header("Contact")
                .and_then(|value| Address::parse(value).ok())
            {
                call.contact_uri = contact.uri;
            }
            let ack = self.build_ack_2xx(&call, &new_branch());
            actions.push(EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: ack.to_bytes(),
            });
            let bye = self.build_bye(&call, call.invite_cseq.saturating_add(1), &new_branch());
            actions.push(EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: bye.to_bytes(),
            });
        } else {
            let ack = self.build_ack_non_2xx(&call, &message);
            actions.push(EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: ack.to_bytes(),
            });
        }
        actions
    }

    fn handle_request(&mut self, message: SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        let Some(method) = message.method().cloned() else {
            return Vec::new();
        };
        let Some(cseq) = message.cseq() else {
            return self.bad_request(&message, source);
        };
        if !self.require_dialog_headers(&message) || cseq.method != method {
            return self.bad_request(&message, source);
        }

        match method {
            Method::Invite => self.handle_invite_request(message, source),
            Method::Ack => self.handle_ack(message, source),
            Method::Bye => self.handle_bye(message, source),
            Method::Cancel => self.handle_cancel(message, source),
            Method::Options => {
                let response = self.build_response(&message, 200, "OK", None, None);
                vec![EngineAction::Send {
                    destination: source,
                    transport: self.config.transport,
                    bytes: response.to_bytes(),
                }]
            }
            _ => {
                let response = self.build_response(&message, 501, "Not Implemented", None, None);
                vec![EngineAction::Send {
                    destination: source,
                    transport: self.config.transport,
                    bytes: response.to_bytes(),
                }]
            }
        }
    }

    fn handle_invite_request(
        &mut self,
        message: SipMessage,
        source: SocketAddr,
    ) -> Vec<EngineAction> {
        let Some(cseq) = message.cseq() else {
            return self.bad_request(&message, source);
        };
        let Some(from) = message
            .header("From")
            .and_then(|value| Address::parse(value).ok())
        else {
            return self.bad_request(&message, source);
        };
        let Some(from_tag) = from.tag().map(str::to_string) else {
            return self.bad_request(&message, source);
        };
        let call_id = message.call_id().unwrap_or_default().to_string();

        if let Some(existing) = &self.call {
            if existing.call_id == call_id {
                if existing.outgoing {
                    return self.respond(
                        &message,
                        source,
                        491,
                        "Request Pending",
                        Some(&existing.local_tag),
                        None,
                    );
                }
                if existing.remote_tag != from_tag {
                    return self.respond(
                        &message,
                        source,
                        481,
                        "Call/Transaction Does Not Exist",
                        None,
                        None,
                    );
                }
                if existing.state == CallState::Incoming {
                    // Retransmitted initial INVITE: repeat the ringing response.
                    let ringing = self.build_response(
                        &message,
                        180,
                        "Ringing",
                        Some(&existing.local_tag),
                        None,
                    );
                    return vec![EngineAction::Send {
                        destination: source,
                        transport: self.config.transport,
                        bytes: ringing.to_bytes(),
                    }];
                }
                if cseq.number == existing.remote_invite_cseq {
                    // Retransmitted INVITE after our 200 OK (the ACK was lost).
                    if let Some(response) = &existing.last_response {
                        return vec![EngineAction::Send {
                            destination: source,
                            transport: self.config.transport,
                            bytes: response.to_bytes(),
                        }];
                    }
                }
                return self.handle_reinvite(message, source);
            }
            let busy_tag = random_tag();
            return self.respond(&message, source, 486, "Busy Here", Some(&busy_tag), None);
        }

        let fallback = Some(source.ip());
        // RFC 3261 allows a late-offer INVITE: an empty body means the caller
        // expects our SDP offer in the 200 OK. Only a body that is present but
        // not usable SDP is rejected with 488.
        let offer = if message.body.is_empty() {
            None
        } else if sdp_content(&message) {
            match Sdp::parse(&message.body_string()) {
                Ok(offer) if self.negotiate_sdp(&offer, fallback).is_some() => Some(offer),
                _ => {
                    return self.respond(
                        &message,
                        source,
                        488,
                        "Not Acceptable Here",
                        Some(&random_tag()),
                        None,
                    );
                }
            }
        } else {
            return self.respond(
                &message,
                source,
                488,
                "Not Acceptable Here",
                Some(&random_tag()),
                None,
            );
        };

        let local_tag = random_tag();
        let call = Call {
            outgoing: false,
            state: CallState::Incoming,
            call_id,
            local_tag: local_tag.clone(),
            remote_tag: from_tag,
            remote_uri: from.uri.clone(),
            display_name: from
                .display_name
                .clone()
                .filter(|name| !name.is_empty())
                .or_else(|| from.user().map(str::to_string))
                .unwrap_or_else(|| from.uri.clone()),
            contact_uri: message
                .header("Contact")
                .and_then(|value| Address::parse(value).ok())
                .map(|address| address.uri)
                .unwrap_or_else(|| from.uri.clone()),
            dest: source,
            invite_cseq: cseq.number,
            remote_invite_cseq: cseq.number,
            next_cseq: 1,
            invite_branch: branch_from_via(&message).unwrap_or_default(),
            invite_uri: from.uri.clone(),
            tx: None,
            auth: DigestAuth::default(),
            auth_attempts: 0,
            media: None,
            offer,
            original_invite: Some(message.clone()),
            last_response: None,
            local_held: false,
            remote_held: false,
            pending_hold: None,
            awaiting_ack: false,
        };

        // RFC 3261 §8.2.6.2: the 100 Trying To header must not carry a tag.
        let trying = self.build_response(&message, 100, "Trying", None, None);
        let ringing = self.build_response(&message, 180, "Ringing", Some(&local_tag), None);
        let actions = vec![
            EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: trying.to_bytes(),
            },
            EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: ringing.to_bytes(),
            },
            call_state_action(&call, "Incoming call"),
        ];
        self.call = Some(call);
        actions
    }

    fn handle_reinvite(&mut self, message: SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        let local_tag = self
            .call
            .as_ref()
            .map(|call| call.local_tag.clone())
            .unwrap_or_default();
        let offer = if sdp_content(&message) {
            Sdp::parse(&message.body_string()).ok()
        } else {
            None
        };
        let Some(offer) = offer else {
            return self.respond(
                &message,
                source,
                488,
                "Not Acceptable Here",
                Some(&local_tag),
                None,
            );
        };
        let Some(negotiated) = self.negotiate_sdp(&offer, Some(source.ip())) else {
            return self.respond(
                &message,
                source,
                488,
                "Not Acceptable Here",
                Some(&local_tag),
                None,
            );
        };
        let direction = negotiated.direction.flip();
        let Some(media) = media_from_negotiated(negotiated, direction, source.ip(), false) else {
            return self.respond(
                &message,
                source,
                488,
                "Not Acceptable Here",
                Some(&local_tag),
                None,
            );
        };
        let answer = sdp::build_answer(
            self.local_rtp(),
            random_u64(),
            media.codec,
            media.dtmf_payload_type,
            direction,
        );
        let response = self.build_response(
            &message,
            200,
            "OK",
            Some(&local_tag),
            Some(("application/sdp", answer)),
        );
        let remote_held = matches!(direction, Direction::RecvOnly | Direction::Inactive);
        let mut actions = vec![EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: response.to_bytes(),
        }];
        if let Some(call) = &mut self.call {
            call.dest = source;
            if let Some(contact) = message
                .header("Contact")
                .and_then(|value| Address::parse(value).ok())
            {
                call.contact_uri = contact.uri;
            }
            call.media = Some(media.clone());
            call.remote_held = remote_held;
            call.state = call.effective_state();
            actions.push(call_state_action(
                call,
                if call.state == CallState::Hold {
                    "On hold"
                } else {
                    "Connected"
                },
            ));
        }
        actions.push(media_action(&media));
        actions
    }

    fn handle_ack(&mut self, message: SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        let Some(cseq) = message.cseq() else {
            return Vec::new();
        };
        let matches = self
            .call
            .as_ref()
            .map(|call| {
                message.call_id() == Some(call.call_id.as_str())
                    && call.remote_invite_cseq == cseq.number
                    && cseq.method == Method::Ack
            })
            .unwrap_or(false);
        if !matches {
            return Vec::new();
        }
        // Negotiate any late-offer answer before mutating the call, so the
        // engine is only borrowed immutably here.
        let late_answer = if sdp_content(&message) {
            Sdp::parse(&message.body_string())
                .ok()
                .and_then(|sdp| self.negotiate_sdp(&sdp, Some(source.ip())))
        } else {
            None
        };
        let call = self.call.as_mut().expect("call exists");
        call.awaiting_ack = false;
        call.dest = source;
        let mut actions = Vec::new();
        // A late-offer call answered with our offer in the 200 OK starts media
        // here, when the remote's SDP answer arrives in the ACK.
        if call.media.is_none() && call.state == CallState::Active {
            if let Some(negotiated) = late_answer {
                let direction = negotiated.direction.flip();
                if let Some(media) =
                    media_from_negotiated(negotiated, direction, source.ip(), false)
                {
                    actions.push(media_action(&media));
                    call.media = Some(media);
                }
            }
        }
        actions
    }

    fn handle_bye(&mut self, message: SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        let call_id = message.call_id().unwrap_or_default();
        let from_tag = message
            .header("From")
            .and_then(|value| Address::parse(value).ok())
            .and_then(|address| address.tag().map(str::to_string));
        let mut target_remote_tag = None;
        if let Some(call) = &self.call {
            if call.call_id == call_id {
                target_remote_tag = Some(call.remote_tag.clone());
            }
        }
        if let Some(call) = &self.dangling {
            if call.call_id == call_id && target_remote_tag.is_none() {
                let response = self.build_response(&message, 200, "OK", None, None);
                self.dangling = None;
                return vec![EngineAction::Send {
                    destination: source,
                    transport: self.config.transport,
                    bytes: response.to_bytes(),
                }];
            }
        }
        let Some(remote_tag) = target_remote_tag else {
            return self.respond(
                &message,
                source,
                481,
                "Call/Transaction Does Not Exist",
                None,
                None,
            );
        };
        if from_tag.as_deref() != Some(remote_tag.as_str()) {
            return self.respond(
                &message,
                source,
                481,
                "Call/Transaction Does Not Exist",
                None,
                None,
            );
        }
        let response = self.build_response(&message, 200, "OK", None, None);
        let mut actions = vec![EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: response.to_bytes(),
        }];
        if let Some(call) = self.call.take() {
            actions.extend(self.end_call_actions(&call, "Call ended"));
        }
        self.bye = None;
        actions
    }

    fn handle_cancel(&mut self, message: SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        let call_id = message.call_id().unwrap_or_default();
        let from_tag = message
            .header("From")
            .and_then(|value| Address::parse(value).ok())
            .and_then(|address| address.tag().map(str::to_string));
        let cseq_number = message.cseq().map(|cseq| cseq.number);
        let matches = self
            .call
            .as_ref()
            .map(|call| {
                !call.outgoing
                    && call.call_id == call_id
                    && call.state == CallState::Incoming
                    && cseq_number == Some(call.remote_invite_cseq)
                    && from_tag.as_deref() == Some(call.remote_tag.as_str())
            })
            .unwrap_or(false);
        if !matches {
            return self.respond(
                &message,
                source,
                481,
                "Call/Transaction Does Not Exist",
                None,
                None,
            );
        }
        let local_tag = self
            .call
            .as_ref()
            .map(|call| call.local_tag.clone())
            .unwrap_or_default();
        let ok = self.build_response(&message, 200, "OK", None, None);
        let mut terminated =
            self.build_response(&message, 487, "Request Terminated", Some(&local_tag), None);
        if let Some(original) = self
            .call
            .as_ref()
            .and_then(|call| call.original_invite.as_ref())
        {
            if let Some(cseq) = original.header("CSeq") {
                terminated.set_header("CSeq", cseq);
            }
        }
        let mut actions = vec![
            EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: ok.to_bytes(),
            },
            EngineAction::Send {
                destination: source,
                transport: self.config.transport,
                bytes: terminated.to_bytes(),
            },
        ];
        if let Some(call) = self.call.take() {
            actions.extend(self.end_call_actions(&call, "Call canceled"));
        }
        actions
    }

    fn bad_request(&self, message: &SipMessage, source: SocketAddr) -> Vec<EngineAction> {
        if message.top_via().is_none() {
            return Vec::new();
        }
        if message.method() == Some(&Method::Invite) {
            log::warn!("SIP incoming INVITE rejected (400 Bad Request) from {source}");
        }
        let response = self.build_response(message, 400, "Bad Request", None, None);
        vec![EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: response.to_bytes(),
        }]
    }

    fn respond(
        &self,
        request: &SipMessage,
        source: SocketAddr,
        code: u16,
        reason: &str,
        tag: Option<&str>,
        body: Option<(&str, String)>,
    ) -> Vec<EngineAction> {
        if request.method() == Some(&Method::Invite) {
            log::warn!("SIP incoming INVITE rejected ({code} {reason}) from {source}");
        }
        let response = self.build_response(request, code, reason, tag, body);
        vec![EngineAction::Send {
            destination: source,
            transport: self.config.transport,
            bytes: response.to_bytes(),
        }]
    }

    fn require_dialog_headers(&self, message: &SipMessage) -> bool {
        if message.top_via().is_none()
            || message.header("From").is_none()
            || message.header("To").is_none()
            || message.header("Call-ID").is_none()
            || message.cseq().is_none()
        {
            return false;
        }
        Address::parse(message.header("From").unwrap_or_default()).is_ok()
            && Address::parse(message.header("To").unwrap_or_default()).is_ok()
    }

    fn absorb_provisional(&mut self, message: &SipMessage) {
        let Some(call) = &mut self.call else {
            return;
        };
        if let Some(tag) = message
            .header("To")
            .and_then(|value| Address::parse(value).ok())
            .and_then(|address| address.tag().map(str::to_string))
        {
            call.remote_tag = tag;
        }
        if let Some(contact) = message
            .header("Contact")
            .and_then(|value| Address::parse(value).ok())
        {
            call.contact_uri = contact.uri;
        }
    }

    fn absorb_dialog_headers(&mut self, message: &SipMessage) {
        self.absorb_provisional(message);
    }

    fn learn_nat_contact(&mut self, message: &SipMessage) {
        let Some(via) = message.top_via() else {
            return;
        };
        let params = via_params(via);
        let Some(received) = param(&params, "received") else {
            return;
        };
        let Ok(ip) = received.parse::<IpAddr>() else {
            return;
        };
        let port = params
            .iter()
            .filter(|(key, _)| key.eq_ignore_ascii_case("rport"))
            .filter_map(|(_, value)| value.parse::<u16>().ok())
            .next()
            .unwrap_or(self.config.local.port());
        let contact = SocketAddr::new(ip, port);
        if !contact.ip().is_unspecified() {
            self.registration.nat_contact = Some(contact);
        }
    }

    fn build_stale_clear(
        &self,
        cseq: u32,
        branch: &str,
        auth: Option<&(String, String)>,
        call_id: &str,
        from_tag: &str,
    ) -> SipMessage {
        let aor = self.aor_uri();
        let mut message = SipMessage::request(Method::Register, self.server_uri());
        self.add_common_headers(
            &mut message,
            branch,
            &aor,
            from_tag,
            &aor,
            None,
            cseq,
            Method::Register,
            call_id,
            true,
        );
        message.set_header("Contact", "*");
        message.set_header("Allow", ALLOW);
        message.set_header("Expires", "0");
        if let Some((name, value)) = auth {
            message.set_header(name, value);
        }
        message
    }

    fn build_register(
        &self,
        cseq: u32,
        branch: &str,
        expires: u32,
        auth: Option<&(String, String)>,
        call_id: &str,
        from_tag: &str,
    ) -> SipMessage {
        let contact = self.contact_uri();
        let aor = self.aor_uri();
        let mut message = SipMessage::request(Method::Register, self.server_uri());
        self.add_common_headers(
            &mut message,
            branch,
            &aor,
            from_tag,
            &aor,
            None,
            cseq,
            Method::Register,
            call_id,
            true,
        );
        message.set_header("Contact", format!("<{contact}>"));
        message.set_header("Allow", ALLOW);
        message.set_header("Expires", expires.to_string());
        if let Some((name, value)) = auth {
            message.set_header(name, value);
        }
        message
    }

    fn build_invite(
        &self,
        call: &Call,
        cseq: u32,
        branch: &str,
        direction: Direction,
        auth: Option<(String, String)>,
    ) -> SipMessage {
        let mut message = SipMessage::request(Method::Invite, &call.invite_uri);
        self.add_common_headers(
            &mut message,
            branch,
            &self.aor_uri(),
            &call.local_tag,
            &call.remote_uri,
            None,
            cseq,
            Method::Invite,
            &call.call_id,
            false,
        );
        message.set_header("Contact", format!("<{}>", self.contact_uri()));
        message.set_header("Allow", ALLOW);
        if let Some((name, value)) = auth {
            message.set_header(&name, value);
        }
        let body = self.build_offer_sdp(direction);
        message.set_header("Content-Type", "application/sdp");
        message.body = body.into_bytes();
        message
    }

    fn build_reinvite(
        &self,
        call: &Call,
        cseq: u32,
        branch: &str,
        direction: Direction,
        auth: Option<(String, String)>,
    ) -> SipMessage {
        let request_uri = if call.contact_uri.is_empty() {
            call.remote_uri.clone()
        } else {
            call.contact_uri.clone()
        };
        let mut message = SipMessage::request(Method::Invite, request_uri);
        self.add_common_headers(
            &mut message,
            branch,
            &self.aor_uri(),
            &call.local_tag,
            &call.remote_uri,
            (!call.remote_tag.is_empty()).then_some(call.remote_tag.as_str()),
            cseq,
            Method::Invite,
            &call.call_id,
            false,
        );
        message.set_header("Contact", format!("<{}>", self.contact_uri()));
        message.set_header("Allow", ALLOW);
        if let Some((name, value)) = auth {
            message.set_header(&name, value);
        }
        let body = self.build_offer_sdp(direction);
        message.set_header("Content-Type", "application/sdp");
        message.body = body.into_bytes();
        message
    }

    fn negotiate_sdp(&self, sdp: &Sdp, fallback_ip: Option<IpAddr>) -> Option<NegotiatedSdp> {
        sdp.negotiate_with(fallback_ip, self.config.codec_preference)
    }

    fn build_offer_sdp(&self, direction: Direction) -> String {
        sdp::build_offer_with_codecs(
            self.local_rtp(),
            random_u64(),
            direction,
            self.config.codec_preference.offered(),
        )
    }

    fn build_ack_2xx(&self, call: &Call, branch: &str) -> SipMessage {
        let request_uri = if call.contact_uri.is_empty() {
            call.remote_uri.clone()
        } else {
            call.contact_uri.clone()
        };
        let mut message = SipMessage::request(Method::Ack, request_uri);
        self.add_common_headers(
            &mut message,
            branch,
            &self.aor_uri(),
            &call.local_tag,
            &call.remote_uri,
            (!call.remote_tag.is_empty()).then_some(call.remote_tag.as_str()),
            call.invite_cseq,
            Method::Ack,
            &call.call_id,
            false,
        );
        message
    }

    fn build_ack_non_2xx(&self, call: &Call, response: &SipMessage) -> SipMessage {
        let mut message = SipMessage::request(Method::Ack, &call.invite_uri);
        for via in response.headers("Via") {
            message.add_header("Via", via);
        }
        if let Some(from) = response.header("From") {
            message.set_header("From", from);
        }
        if let Some(to) = response.header("To") {
            message.set_header("To", to);
        }
        message.set_header("Call-ID", &call.call_id);
        message.set_header("CSeq", format!("{} ACK", call.invite_cseq));
        message.set_header("Max-Forwards", "70");
        message.set_header("User-Agent", &self.config.user_agent);
        message
    }

    fn build_bye(&self, call: &Call, cseq: u32, branch: &str) -> SipMessage {
        let request_uri = if call.contact_uri.is_empty() {
            call.remote_uri.clone()
        } else {
            call.contact_uri.clone()
        };
        let mut message = SipMessage::request(Method::Bye, request_uri);
        self.add_common_headers(
            &mut message,
            branch,
            &self.aor_uri(),
            &call.local_tag,
            &call.remote_uri,
            (!call.remote_tag.is_empty()).then_some(call.remote_tag.as_str()),
            cseq,
            Method::Bye,
            &call.call_id,
            false,
        );
        message
    }

    fn build_cancel(&self, call: &Call, branch: &str) -> SipMessage {
        let mut message = SipMessage::request(Method::Cancel, &call.invite_uri);
        self.add_common_headers(
            &mut message,
            branch,
            &self.aor_uri(),
            &call.local_tag,
            &call.remote_uri,
            (!call.remote_tag.is_empty()).then_some(call.remote_tag.as_str()),
            call.invite_cseq,
            Method::Cancel,
            &call.call_id,
            false,
        );
        message
    }

    #[allow(clippy::too_many_arguments)]
    fn add_common_headers(
        &self,
        message: &mut SipMessage,
        branch: &str,
        from_uri: &str,
        from_tag: &str,
        to_uri: &str,
        to_tag: Option<&str>,
        cseq: u32,
        method: Method,
        call_id: &str,
        plain_from: bool,
    ) {
        message.add_header(
            "Via",
            match self.config.transport {
                Transport::Udp => format!(
                    "SIP/2.0/UDP {}:{};rport;branch={}",
                    ip_for_uri(self.via_ip()),
                    self.via_port(),
                    branch
                ),
                Transport::Tcp => format!(
                    "SIP/2.0/TCP {}:{};branch={}",
                    ip_for_uri(self.via_ip()),
                    self.via_port(),
                    branch
                ),
            },
        );
        message.set_header("Max-Forwards", "70");
        message.set_header(
            "From",
            if plain_from {
                format!("<{}>;tag={}", from_uri, from_tag)
            } else {
                format!(
                    "\"{}\" <{}>;tag={}",
                    quote_display(&self.config.display_name),
                    from_uri,
                    from_tag
                )
            },
        );
        message.set_header(
            "To",
            match to_tag {
                Some(tag) => format!("<{}>;tag={}", to_uri, tag),
                None => format!("<{}>", to_uri),
            },
        );
        message.set_header("Call-ID", call_id);
        message.set_header("CSeq", format!("{} {}", cseq, method.as_str()));
        message.set_header("User-Agent", &self.config.user_agent);
    }

    fn build_response(
        &self,
        request: &SipMessage,
        code: u16,
        reason: &str,
        local_tag: Option<&str>,
        body: Option<(&str, String)>,
    ) -> SipMessage {
        let mut response = SipMessage::response(code, reason);
        for via in request.headers("Via") {
            response.add_header("Via", via);
        }
        for route in request.headers("Record-Route") {
            response.add_header("Record-Route", route);
        }
        if let Some(from) = request.header("From") {
            response.set_header("From", from);
        }
        if let Some(to) = request.header("To") {
            response.set_header(
                "To",
                match local_tag {
                    Some(tag) => with_tag(to, tag),
                    None => to.to_string(),
                },
            );
        }
        if let Some(call_id) = request.header("Call-ID") {
            response.set_header("Call-ID", call_id);
        }
        if let Some(cseq) = request.header("CSeq") {
            response.set_header("CSeq", cseq);
        }
        response.set_header("Contact", format!("<{}>", self.contact_uri()));
        response.set_header("Allow", ALLOW);
        response.set_header("User-Agent", &self.config.user_agent);
        if let Some((content_type, body)) = body {
            response.set_header("Content-Type", content_type);
            response.body = body.into_bytes();
        }
        response
    }

    fn end_call_actions(&self, call: &Call, detail: &str) -> Vec<EngineAction> {
        let mut actions = Vec::new();
        if call.media.is_some() {
            actions.push(EngineAction::MediaStopped);
        }
        actions.push(EngineAction::CallState {
            state: CallState::Idle,
            remote_uri: call.remote_uri.clone(),
            display_name: call.display_name.clone(),
            detail: detail.to_string(),
        });
        actions
    }

    fn local_rtp(&self) -> RtpEndpoint {
        // Advertise the STUN public IP (the RTP socket keeps its local port);
        // symmetric RTP latching still pins the real inbound source.
        let ip = self
            .registration
            .nat_contact
            .map(|contact| contact.ip())
            .unwrap_or_else(|| self.config.local.ip());
        RtpEndpoint {
            ip,
            port: self.config.rtp_port,
        }
    }

    /// True when the local address is not routable from the registrar, so the
    /// registration must be refreshed aggressively to hold the NAT pinhole.
    fn behind_nat(&self) -> bool {
        self.registration.nat_contact.is_some() || is_private_ip(self.config.local.ip())
    }

    /// Public address, when STUN/NAT discovery provided one, else the local one.
    fn via_ip(&self) -> IpAddr {
        self.registration
            .nat_contact
            .map(|contact| contact.ip())
            .unwrap_or_else(|| self.config.local.ip())
    }

    fn via_port(&self) -> u16 {
        self.registration
            .nat_contact
            .map(|contact| contact.port())
            .unwrap_or_else(|| self.config.local.port())
    }

    fn contact_uri(&self) -> String {
        let (ip, port) = match self.registration.nat_contact {
            Some(contact) => (contact.ip(), contact.port()),
            None => (self.config.local.ip(), self.config.local.port()),
        };
        format!(
            "sip:{}@{}:{};transport={}",
            self.config.username,
            ip_for_uri(ip),
            port,
            self.config.transport.param()
        )
    }

    fn aor_uri(&self) -> String {
        format!("sip:{}@{}", self.config.username, self.uri_host_with_port())
    }

    fn server_uri(&self) -> String {
        let host = self.uri_host_with_port();
        match self.config.transport {
            Transport::Udp => format!("sip:{host}"),
            Transport::Tcp => format!("sip:{host};transport=tcp"),
        }
    }

    fn uri_host_with_port(&self) -> String {
        let host = if self.config.server.contains(':') && !self.config.server.starts_with('[') {
            format!("[{}]", self.config.server)
        } else {
            self.config.server.clone()
        };
        if self.config.port == 5060 {
            host
        } else {
            format!("{host}:{}", self.config.port)
        }
    }

    fn resolve_target(&self, target: &str) -> Option<String> {
        let target = target.trim();
        if target.is_empty()
            || target.len() > 255
            || target
                .bytes()
                .any(|byte| byte.is_ascii_control() || matches!(byte, b' ' | b'<' | b'>' | b'"'))
        {
            return None;
        }
        if sip::is_sip_uri(target) {
            return Some(target.to_string());
        }
        if target.contains(':') && target.to_ascii_lowercase().starts_with("tel:") {
            let number = &target[4..];
            return Some(format!("sip:{}@{}", number, self.uri_host_with_port()));
        }
        if target.contains('@') {
            return Some(format!("sip:{target}"));
        }
        Some(format!("sip:{}@{}", target, self.uri_host_with_port()))
    }
}

fn registration_action(registered: bool, reason: &str) -> EngineAction {
    EngineAction::Registration {
        registered,
        reason: reason.to_string(),
    }
}

fn call_state_action(call: &Call, detail: &str) -> EngineAction {
    EngineAction::CallState {
        state: call.state,
        remote_uri: call.remote_uri.clone(),
        display_name: call.display_name.clone(),
        detail: detail.to_string(),
    }
}

fn active_detail(call: &Call) -> &'static str {
    if call.state == CallState::Hold {
        "On hold"
    } else {
        "Connected"
    }
}

fn media_action(media: &Media) -> EngineAction {
    EngineAction::MediaStarted {
        remote: media.endpoint,
        codec: media.codec,
        direction: media.direction,
        dtmf_payload_type: media.dtmf_payload_type,
        sample_rate: CLOCK_RATE,
        early: media.early,
    }
}

fn media_from_negotiated(
    negotiated: NegotiatedSdp,
    direction: Direction,
    fallback_ip: IpAddr,
    early: bool,
) -> Option<Media> {
    let (ip, port) = (negotiated.endpoint.ip, negotiated.endpoint.port);
    let endpoint = RtpEndpoint {
        ip: if ip.is_unspecified() { fallback_ip } else { ip },
        port,
    };
    Some(Media {
        endpoint,
        codec: negotiated.codec,
        dtmf_payload_type: negotiated.dtmf_payload_type,
        direction,
        early,
    })
}

/// CRLF keepalive ping/pong (2-4 bytes of CR/LF); never parsed or logged.
pub(crate) fn is_keepalive(data: &[u8]) -> bool {
    !data.is_empty() && data.len() <= 4 && data.iter().all(|byte| matches!(byte, b'\r' | b'\n'))
}

/// RFC1918 / CGNAT / loopback / link-local: not routable from the registrar.
pub(crate) fn is_private_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let octets = v4.octets();
            v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || (octets[0] == 100 && (64..=127).contains(&octets[1])) // 100.64.0.0/10
        }
        IpAddr::V6(v6) => v6.is_loopback() || v6.is_unicast_link_local() || v6.is_unique_local(),
    }
}

/// Compact one-line RX summary for release-build diagnostics.
fn log_rx(message: &SipMessage, source: SocketAddr) {
    let call_id = message.call_id().unwrap_or("-");
    let cseq = message
        .cseq()
        .map(|cseq| format!("{} {}", cseq.number, cseq.method))
        .unwrap_or_else(|| "-".to_string());
    match &message.start {
        StartLine::Request { method, uri } => log::info!(
            "SIP RX {method} {uri} from {source} Call-ID={call_id} CSeq={cseq} len={}",
            message.body.len()
        ),
        StartLine::Response { code, reason } => {
            log::info!("SIP RX {code} {reason} from {source} Call-ID={call_id} CSeq={cseq}")
        }
    }
}

fn sdp_content(message: &SipMessage) -> bool {
    if let Some(content_type) = message.content_type() {
        return content_type
            .split(';')
            .next()
            .map(|value| value.trim().eq_ignore_ascii_case("application/sdp"))
            .unwrap_or(false);
    }
    message.body.starts_with(b"v=0")
}

fn registration_expires(message: &SipMessage, default_expires: u32) -> u32 {
    if let Some(expires) = message
        .header("Expires")
        .and_then(|value| value.trim().parse::<u32>().ok())
    {
        return expires;
    }
    message
        .header("Contact")
        .and_then(|value| Address::parse(value).ok())
        .and_then(|address| address.param("expires").and_then(|v| v.parse().ok()))
        .unwrap_or(default_expires)
}

fn registration_failure_reason(code: u16, reason: &str) -> String {
    match code {
        403 => "Forbidden".to_string(),
        408 => "No response".to_string(),
        500 => "Server error".to_string(),
        _ if !reason.is_empty() => reason.to_string(),
        _ => format!("Registration failed ({code})"),
    }
}

/// Backoff steps for automatic re-registration: 5s, 10s, 20s, 30s, then 60s.
fn registration_retry_delay_ms(attempt: u8) -> u64 {
    match attempt {
        0 => 5_000,
        1 => 10_000,
        2 => 20_000,
        3 => 30_000,
        _ => 60_000,
    }
}

/// Transient failures worth retrying. Credential failures (401/403) and other
/// 4xx are permanent for the same account.
fn registration_retryable(code: u16) -> bool {
    code == 408 || (500..600).contains(&code)
}

fn call_failure_reason(code: u16, reason: &str) -> String {
    match code {
        408 => "No answer".to_string(),
        480 => "Unavailable".to_string(),
        486 => "Busy".to_string(),
        487 => "Call canceled".to_string(),
        603 => "Declined".to_string(),
        404 => "Not found".to_string(),
        _ if !reason.is_empty() => reason.to_string(),
        _ => format!("Call failed ({code})"),
    }
}

fn transaction_send(transaction: &Transaction, transport: Transport) -> EngineAction {
    EngineAction::Send {
        destination: transaction.destination,
        transport,
        bytes: transaction.bytes.clone(),
    }
}

fn branch_from_via(message: &SipMessage) -> Option<String> {
    let params = via_params(message.top_via()?);
    param(&params, "branch").map(str::to_string)
}

fn display_from_target(target: &str) -> String {
    let target = target.trim();
    if sip::is_sip_uri(target) {
        sip::sip_user(target)
            .map(str::to_string)
            .unwrap_or_else(|| target.to_string())
    } else {
        target.to_string()
    }
}

fn ip_for_uri(ip: IpAddr) -> String {
    match ip {
        IpAddr::V6(ip) => format!("[{ip}]"),
        IpAddr::V4(ip) => ip.to_string(),
    }
}

fn quote_display(value: &str) -> String {
    value.replace('\\', "\\\\").replace('"', "\\\"")
}

fn new_branch() -> String {
    format!("z9hG4bK{}", random_hex(16))
}

fn random_tag() -> String {
    format!("{:08x}", rand::thread_rng().gen::<u32>())
}

fn random_u64() -> u64 {
    rand::thread_rng().gen()
}

fn random_hex(hex_chars: usize) -> String {
    let mut value = String::with_capacity(hex_chars);
    while value.len() < hex_chars {
        value.push_str(&format!("{:016x}", random_u64()));
    }
    value.truncate(hex_chars);
    value
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_carrier_failures_to_clean_ui_reasons() {
        assert_eq!(call_failure_reason(486, "Busy Here"), "Busy");
        assert_eq!(
            call_failure_reason(487, "Request Terminated"),
            "Call canceled"
        );
        assert_eq!(call_failure_reason(603, "Decline"), "Declined");
        assert_eq!(call_failure_reason(408, "Request Timeout"), "No answer");
        assert_eq!(
            call_failure_reason(480, "Temporarily Unavailable"),
            "Unavailable"
        );
    }

    #[test]
    fn escapes_display_names_and_builds_bracketed_ipv6_uris() {
        assert_eq!(quote_display("A \"B\" \\ C"), "A \\\"B\\\" \\\\ C");
        assert_eq!(ip_for_uri("2001:db8::1".parse().unwrap()), "[2001:db8::1]");
        assert_eq!(ip_for_uri("192.0.2.1".parse().unwrap()), "192.0.2.1");
    }

    #[test]
    fn detects_nat_unfriendly_local_addresses() {
        assert!(is_private_ip("192.168.0.110".parse().unwrap()));
        assert!(is_private_ip("10.0.0.5".parse().unwrap()));
        assert!(is_private_ip("172.16.4.1".parse().unwrap()));
        assert!(is_private_ip("100.100.0.1".parse().unwrap())); // CGNAT
        assert!(!is_private_ip("203.0.113.9".parse().unwrap()));
        assert!(!is_private_ip("8.8.8.8".parse().unwrap()));
    }
}
