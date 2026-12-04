use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use sip_core::codec::CodecPreference;
use sip_core::engine::Transport;
use sip_core::runtime::{CoreCallbacks, CoreConfig, NativeCore};
use sip_core::sip::{with_tag, Method, SipMessage};

#[derive(Default)]
struct RecordingCallbacks {
    registered: AtomicBool,
    call_state: AtomicI32,
    detail: std::sync::Mutex<String>,
}

impl RecordingCallbacks {
    fn new() -> Self {
        Self {
            registered: AtomicBool::new(false),
            call_state: AtomicI32::new(-1),
            detail: std::sync::Mutex::new(String::new()),
        }
    }
}

impl CoreCallbacks for RecordingCallbacks {
    fn on_registration_state(&self, registered: bool, _reason: &str) {
        self.registered.store(registered, Ordering::SeqCst);
    }

    fn on_call_state(&self, state: i32, _remote_uri: &str, _display_name: &str, detail: &str) {
        self.call_state.store(state, Ordering::SeqCst);
        *self.detail.lock().unwrap() = detail.to_string();
    }

    fn on_media_active(&self, _active: bool, _sample_rate: u32) {}
}

fn response(request: &SipMessage, code: u16, reason: &str) -> SipMessage {
    let mut response = SipMessage::response(code, reason);
    for via in request.headers("Via") {
        response.add_header("Via", via);
    }
    response.set_header("From", request.header("From").unwrap());
    response.set_header("To", with_tag(request.header("To").unwrap(), "server-tag"));
    response.set_header("Call-ID", request.call_id().unwrap());
    response.set_header("CSeq", request.header("CSeq").unwrap());
    response.set_header("Contact", "<sip:alice@127.0.0.1>;expires=600");
    response
}

fn receive(server: &UdpSocket, method: Method) -> (SipMessage, std::net::SocketAddr) {
    let deadline = Instant::now() + Duration::from_secs(4);
    let mut buffer = [0u8; 8192];
    while Instant::now() < deadline {
        match server.recv_from(&mut buffer) {
            Ok((length, source)) => {
                if let Ok(message) = SipMessage::parse(&buffer[..length]) {
                    if message.method() == Some(&method) {
                        return (message, source);
                    }
                }
            }
            Err(_) => break,
        }
    }
    panic!("did not receive {method} before timeout");
}

fn wait_for(condition: impl Fn() -> bool, what: &str) {
    let deadline = Instant::now() + Duration::from_secs(4);
    while Instant::now() < deadline {
        if condition() {
            return;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    panic!("timed out waiting for {what}");
}

#[test]
fn registers_and_places_a_call_over_real_udp() {
    let server = UdpSocket::bind("127.0.0.1:0").expect("bind test server");
    let port = server.local_addr().unwrap().port();
    server
        .set_read_timeout(Some(Duration::from_millis(250)))
        .unwrap();

    let callbacks = Arc::new(RecordingCallbacks::new());
    let core = NativeCore::start(
        CoreConfig {
            username: "alice".into(),
            password: "secret".into(),
            server: "127.0.0.1".into(),
            port,
            transport: Transport::Udp,
            codec_preference: CodecPreference::Auto,
            stun_enabled: false,
        },
        callbacks.clone(),
    )
    .expect("start core");

    let (mut register, mut source) = receive(&server, Method::Register);
    if register.header("Contact") == Some("*") {
        // RFC 3261 stale-binding cleanup: acknowledge it, then answer the real
        // REGISTER that follows.
        server
            .send_to(&response(&register, 200, "OK").to_bytes(), source)
            .unwrap();
        let (next, next_source) = receive(&server, Method::Register);
        register = next;
        source = next_source;
    }
    server
        .send_to(&response(&register, 200, "OK").to_bytes(), source)
        .unwrap();
    wait_for(
        || callbacks.registered.load(Ordering::SeqCst),
        "registration",
    );

    assert!(core.place_call("100"));
    let (invite, source) = receive(&server, Method::Invite);
    assert!(core.has_active_call());
    server
        .send_to(&response(&invite, 486, "Busy Here").to_bytes(), source)
        .unwrap();
    wait_for(
        || callbacks.call_state.load(Ordering::SeqCst) == 0,
        "call to end",
    );
    assert_eq!(callbacks.detail.lock().unwrap().as_str(), "Busy");
    assert!(!core.has_active_call());
}

#[test]
fn an_idle_core_has_no_active_call() {
    let server = UdpSocket::bind("127.0.0.1:0").expect("bind test server");
    let port = server.local_addr().unwrap().port();
    server
        .set_read_timeout(Some(Duration::from_millis(250)))
        .unwrap();

    let callbacks = Arc::new(RecordingCallbacks::new());
    let core = NativeCore::start(
        CoreConfig {
            username: "alice".into(),
            password: "secret".into(),
            server: "127.0.0.1".into(),
            port,
            transport: Transport::Udp,
            codec_preference: CodecPreference::Auto,
            stun_enabled: false,
        },
        callbacks.clone(),
    )
    .expect("start core");

    assert!(!core.has_active_call());
}
