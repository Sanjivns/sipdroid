use sip_core::engine::{
    AccountConfig, CallState, EngineAction, SipEngine, Transport, DEFAULT_EXPIRES,
};
use sip_core::sip::{with_tag, Method, SipMessage};
use sip_core::{stun, Codec, DtmfTone, Sdp};
use std::net::SocketAddr;

const REGISTRAR: &str = "203.0.113.1:5060";
const REMOTE: &str = "198.51.100.5:5060";

fn account() -> AccountConfig {
    AccountConfig::new(
        "alice",
        "secret",
        "sip.example.com",
        5060,
        Transport::Udp,
        "192.168.1.10:5060".parse().unwrap(),
        REGISTRAR.parse().unwrap(),
    )
    .with_rtp_port(4000)
    .with_expires(600)
    // Most tests exercise the normal REGISTER flow; stale cleanup is tested
    // separately with clear_stale_bindings enabled.
    .with_clear_stale_bindings(false)
}

fn engine() -> SipEngine {
    SipEngine::new(account())
}

fn clearing_engine() -> SipEngine {
    let account = account()
        .with_expires(DEFAULT_EXPIRES)
        .with_clear_stale_bindings(true);
    SipEngine::new(account)
}

fn sends(actions: &[EngineAction]) -> Vec<SipMessage> {
    actions
        .iter()
        .filter_map(|action| match action {
            EngineAction::Send { bytes, .. } => SipMessage::parse(bytes).ok(),
            _ => None,
        })
        .collect()
}

fn first_send(actions: &[EngineAction]) -> SipMessage {
    let messages = sends(actions);
    assert!(
        !messages.is_empty(),
        "expected a SIP message, got {actions:?}"
    );
    messages.into_iter().next().unwrap()
}

fn has_call_state(actions: &[EngineAction], state: CallState) -> bool {
    actions.iter().any(|action| {
        matches!(
            action,
            EngineAction::CallState {
                state: actual,
                ..
            } if *actual == state
        )
    })
}

/// Raw payloads of every `Send` action, including non-SIP keepalive pings.
fn raw_sends(actions: &[EngineAction]) -> Vec<Vec<u8>> {
    actions
        .iter()
        .filter_map(|action| match action {
            EngineAction::Send { bytes, .. } => Some(bytes.clone()),
            _ => None,
        })
        .collect()
}

fn response(
    request: &SipMessage,
    code: u16,
    reason: &str,
    to_tag: Option<&str>,
    body: Option<(&str, &str)>,
    extra: &[(&str, &str)],
) -> SipMessage {
    let mut message = SipMessage::response(code, reason);
    for via in request.headers("Via") {
        message.add_header("Via", via);
    }
    message.set_header("From", request.header("From").unwrap());
    let to = request.header("To").unwrap();
    message.set_header(
        "To",
        match to_tag {
            Some(tag) => with_tag(to, tag),
            None => to.to_string(),
        },
    );
    message.set_header("Call-ID", request.call_id().unwrap());
    message.set_header("CSeq", request.header("CSeq").unwrap());
    for (name, value) in extra {
        message.set_header(name, *value);
    }
    if let Some((content_type, text)) = body {
        message.set_header("Content-Type", content_type);
        message.body = text.as_bytes().to_vec();
    }
    message
}

fn request(
    method: Method,
    uri: &str,
    from: &str,
    to: &str,
    call_id: &str,
    cseq: u32,
    body: Option<(&str, &str)>,
) -> SipMessage {
    let mut message = SipMessage::request(method.clone(), uri);
    message.add_header(
        "Via",
        format!("SIP/2.0/UDP {REMOTE};rport;branch=z9hG4bK{}", cseq),
    );
    message.set_header("Max-Forwards", "70");
    message.set_header("From", from);
    message.set_header("To", to);
    message.set_header("Call-ID", call_id);
    message.set_header("CSeq", format!("{cseq} {method}"));
    if let Some((content_type, text)) = body {
        message.set_header("Content-Type", content_type);
        message.body = text.as_bytes().to_vec();
    }
    message
}

fn register(engine: &mut SipEngine, now: u64) -> SipMessage {
    let actions = engine.register(now);
    let register = first_send(&actions);
    assert_eq!(register.method(), Some(&Method::Register));
    let response = response(&register, 200, "OK", None, None, &[("Expires", "600")]);
    let actions = engine.handle_message(response, REGISTRAR.parse().unwrap(), now + 10);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: true,
            ..
        }
    )));
    register
}

fn outgoing_call(engine: &mut SipEngine) -> (SipMessage, String) {
    let actions = engine.place_call("bob", 1_000).expect("call placed");
    assert!(has_call_state(&actions, CallState::Dialing));
    let invite = first_send(&actions);
    let call_id = invite.call_id().unwrap().to_string();
    let to_tag = "remote-tag-1";
    let trying = response(&invite, 100, "Trying", Some(to_tag), None, &[]);
    engine.handle_message(trying, REGISTRAR.parse().unwrap(), 1_100);
    let ringing = response(&invite, 180, "Ringing", Some(to_tag), None, &[]);
    let actions = engine.handle_message(ringing, REGISTRAR.parse().unwrap(), 1_200);
    assert!(has_call_state(&actions, CallState::Ringing));
    (invite, call_id)
}

const OFFER: &str = "v=0\r\n\
o=- 1 1 IN IP4 198.51.100.5\r\n\
s=-\r\n\
c=IN IP4 198.51.100.5\r\n\
t=0 0\r\n\
m=audio 5000 RTP/AVP 8 101\r\n\
a=rtpmap:8 PCMA/8000\r\n\
a=rtpmap:101 telephone-event/8000\r\n\
a=fmtp:101 0-16\r\n\
a=ptime:20\r\n\
a=sendrecv\r\n";

const HOLD_ANSWER: &str = "v=0\r\n\
o=- 2 1 IN IP4 198.51.100.5\r\n\
s=-\r\n\
c=IN IP4 198.51.100.5\r\n\
t=0 0\r\n\
m=audio 5000 RTP/AVP 8 101\r\n\
a=rtpmap:8 PCMA/8000\r\n\
a=rtpmap:101 telephone-event/8000\r\n\
a=recvonly\r\n";

#[test]
fn register_401_200_refreshes_behind_nat() {
    let mut engine = engine();
    let actions = engine.register(0);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: false,
            reason
        } if reason == "Registering"
    )));
    let first = first_send(&actions);
    assert_eq!(first.method(), Some(&Method::Register));
    assert!(first.header("Via").unwrap().contains(";rport;"));
    assert_eq!(first.header("Expires"), Some("600"));
    assert_eq!(
        first.header("Allow"),
        Some("INVITE, ACK, CANCEL, BYE, OPTIONS")
    );
    assert!(first
        .header("Contact")
        .unwrap()
        .contains("192.168.1.10:5060"));
    assert!(!first
        .to_bytes()
        .windows(9)
        .any(|window| window == b"SUBSCRIBE"));

    let challenge = response(
        &first,
        401,
        "Unauthorized",
        None,
        None,
        &[(
            "WWW-Authenticate",
            "Digest realm=\"sip.example.com\", nonce=\"nonce-1\", qop=\"auth\", opaque=\"opaque-1\", algorithm=MD5",
        )],
    );
    let actions = engine.handle_message(challenge, REGISTRAR.parse().unwrap(), 100);
    let authenticated = first_send(&actions);
    assert_eq!(authenticated.method(), Some(&Method::Register));
    let authorization = authenticated.header("Authorization").unwrap();
    assert!(authorization.starts_with("Digest "));
    assert!(authorization.contains("username=\"alice\""));
    assert!(authorization.contains("uri=\"sip:sip.example.com\""));
    assert!(authorization.contains("qop=auth"));
    assert!(authorization.contains("nc=00000001"));
    assert!(authorization.contains("opaque=\"opaque-1\""));
    assert_eq!(authenticated.header("CSeq"), Some("2 REGISTER"));
    assert_eq!(authenticated.call_id(), first.call_id());

    let success = response(
        &authenticated,
        200,
        "OK",
        None,
        None,
        &[
            ("Expires", "600"),
            ("Contact", "<sip:alice@203.0.113.1:5060>;expires=600"),
        ],
    );
    let actions = engine.handle_message(success, REGISTRAR.parse().unwrap(), 200);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: true,
            reason
        } if reason == "OK"
    )));
    assert!(engine.is_registered());

    // The LAN address is private, so the refresh is capped to 90 s (from the
    // 200 OK at t=200) rather than 80% of the granted 600 s expiry.
    assert!(sends(&engine.tick(90_199)).is_empty());
    let refresh_actions = engine.tick(90_200);
    let refresh = first_send(&refresh_actions);
    assert_eq!(refresh.method(), Some(&Method::Register));
    assert_eq!(refresh.header("CSeq"), Some("3 REGISTER"));
    assert_eq!(refresh.call_id(), first.call_id());
}

#[test]
fn stun_nat_contact_is_used_in_via_and_contact() {
    let mut engine = engine();
    let mapped: SocketAddr = "203.0.113.9:62000".parse().unwrap();
    engine.set_nat_contact(mapped);

    let actions = engine.register(0);
    let first = first_send(&actions);
    assert_eq!(first.method(), Some(&Method::Register));
    assert!(
        first
            .header("Contact")
            .unwrap()
            .contains("sip:alice@203.0.113.9:62000"),
        "Contact={:?}",
        first.header("Contact"),
    );
    assert!(
        first.top_via().unwrap().contains("203.0.113.9:62000"),
        "Via={:?}",
        first.top_via(),
    );

    // The STUN contact survives the reset that register() performs.
    let success = response(&first, 200, "OK", None, None, &[("Expires", "120")]);
    engine.handle_message(success, REGISTRAR.parse().unwrap(), 10);
    let refresh = first_send(&engine.tick(90_010));
    assert_eq!(refresh.method(), Some(&Method::Register));
    assert!(refresh
        .header("Contact")
        .unwrap()
        .contains("sip:alice@203.0.113.9:62000"));
    assert!(refresh.top_via().unwrap().contains("203.0.113.9:62000"));
}

#[test]
fn register_uses_local_contact_without_stun_and_refreshes_ninety_seconds() {
    let mut engine = engine();
    let actions = engine.register(0);
    let first = first_send(&actions);
    assert_eq!(first.method(), Some(&Method::Register));
    // No STUN mapping: keep the private LAN address in Contact and Via so the
    // server's own NAT traversal routes INVITEs back to the REGISTER source.
    assert!(
        first
            .header("Contact")
            .unwrap()
            .contains("sip:alice@192.168.1.10:5060"),
        "Contact={:?}",
        first.header("Contact"),
    );
    assert!(first.top_via().unwrap().contains("192.168.1.10:5060"));
    assert_eq!(
        first.header("Allow"),
        Some("INVITE, ACK, CANCEL, BYE, OPTIONS")
    );

    let success = response(&first, 200, "OK", None, None, &[("Expires", "600")]);
    engine.handle_message(success, REGISTRAR.parse().unwrap(), 100);
    assert!(sends(&engine.tick(90_099)).is_empty());
    let refresh = first_send(&engine.tick(90_100));
    assert_eq!(refresh.method(), Some(&Method::Register));
    assert!(refresh
        .header("Contact")
        .unwrap()
        .contains("sip:alice@192.168.1.10:5060"));
}

#[test]
fn stun_cone_mapping_rejects_symmetric_and_accepts_cone() {
    let local: SocketAddr = "192.168.0.110:49409".parse().unwrap();
    let cone: SocketAddr = "203.0.113.9:49409".parse().unwrap();
    let symmetric_a: SocketAddr = "203.0.113.9:28551".parse().unwrap();
    let symmetric_b: SocketAddr = "203.0.113.9:31117".parse().unwrap();

    assert_eq!(
        stun::cone_mapping(local, &[Some(cone), Some(cone)]),
        Some(cone)
    );
    // Matching mappings with a translated external port are still cone NAT.
    let translated: SocketAddr = "103.132.181.205:28551".parse().unwrap();
    assert_eq!(
        stun::cone_mapping(local, &[Some(translated), Some(translated)]),
        Some(translated)
    );
    assert_eq!(
        stun::cone_mapping(local, &[Some(symmetric_a), Some(symmetric_b)]),
        None
    );
    assert_eq!(stun::cone_mapping(local, &[Some(symmetric_a), None]), None);
}

#[test]
fn register_clears_stale_bindings_then_registers() {
    let mut engine = clearing_engine();
    let actions = engine.register(0);
    let clear = first_send(&actions);
    assert_eq!(clear.method(), Some(&Method::Register));
    assert_eq!(clear.header("Contact"), Some("*"));
    assert_eq!(clear.header("Expires"), Some("0"));
    // Old Sipdroid 7.1 REGISTER From form: no quoted display name.
    assert!(clear
        .header("From")
        .unwrap()
        .starts_with("<sip:alice@sip.example.com>;tag="));

    let ok = response(&clear, 200, "OK", None, None, &[]);
    let actions = engine.handle_message(ok, REGISTRAR.parse().unwrap(), 10);
    let register = first_send(&actions);
    assert_eq!(register.method(), Some(&Method::Register));
    assert_eq!(register.header("Expires"), Some("120"));
    assert!(register
        .header("Contact")
        .unwrap()
        .contains("sip:alice@192.168.1.10:5060"));

    let ok = response(&register, 200, "OK", None, None, &[("Expires", "120")]);
    let actions = engine.handle_message(ok, REGISTRAR.parse().unwrap(), 20);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: true,
            ..
        }
    )));
}

#[test]
fn register_clear_handles_auth_challenge() {
    let mut engine = clearing_engine();
    let clear = first_send(&engine.register(0));
    let challenge = response(
        &clear,
        401,
        "Unauthorized",
        None,
        None,
        &[(
            "WWW-Authenticate",
            "Digest realm=\"sip.example.com\", nonce=\"nonce-1\", qop=\"auth\", algorithm=MD5",
        )],
    );
    let actions = engine.handle_message(challenge, REGISTRAR.parse().unwrap(), 10);
    let authed = first_send(&actions);
    assert_eq!(authed.header("Contact"), Some("*"));
    assert_eq!(authed.header("Expires"), Some("0"));
    assert!(authed
        .header("Authorization")
        .unwrap()
        .starts_with("Digest "));

    let ok = response(&authed, 200, "OK", None, None, &[]);
    let actions = engine.handle_message(ok, REGISTRAR.parse().unwrap(), 20);
    let register = first_send(&actions);
    assert_eq!(register.header("Expires"), Some("120"));
    assert!(register
        .header("Contact")
        .unwrap()
        .contains("sip:alice@192.168.1.10:5060"));
}

#[test]
fn register_clear_falls_back_when_contact_star_rejected() {
    let mut engine = clearing_engine();
    let clear = first_send(&engine.register(0));
    assert_eq!(clear.header("Contact"), Some("*"));
    let rejected = response(&clear, 403, "Forbidden", None, None, &[]);
    let actions = engine.handle_message(rejected, REGISTRAR.parse().unwrap(), 10);
    let register = first_send(&actions);
    assert_eq!(register.method(), Some(&Method::Register));
    assert_eq!(register.header("Expires"), Some("120"));
    assert!(register
        .header("Contact")
        .unwrap()
        .contains("sip:alice@192.168.1.10:5060"));
}

#[test]
fn default_registration_expiry_is_short() {
    assert_eq!(DEFAULT_EXPIRES, 120);
}

#[test]
fn register_learns_nat_contact_from_received_and_rport() {
    let mut engine = engine();
    let actions = engine.register(0);
    let first = first_send(&actions);
    let mut success = response(&first, 200, "OK", None, None, &[("Expires", "600")]);
    success.set_header(
        "Via",
        format!(
            "{};received=203.0.113.77;rport=62000",
            first.top_via().unwrap()
        ),
    );
    engine.handle_message(success, REGISTRAR.parse().unwrap(), 10);
    let refresh = first_send(&engine.tick(480_010));
    assert!(refresh
        .header("Contact")
        .unwrap()
        .contains("sip:alice@203.0.113.77:62000"));
}

#[test]
fn invite_stops_timer_a_on_any_1xx_and_completes_with_ack_bye() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.place_call("bob", 1_000).expect("place call");
    assert!(has_call_state(&actions, CallState::Dialing));
    let invite = first_send(&actions);
    assert_eq!(invite.method(), Some(&Method::Invite));
    assert_eq!(invite.request_uri(), Some("sip:bob@sip.example.com"));
    let sdp = Sdp::parse(&invite.body_string()).unwrap();
    let negotiated = sdp.negotiate(None).unwrap();
    assert_eq!(negotiated.codec, Codec::Pcma);
    assert_eq!(negotiated.dtmf_payload_type, Some(101));

    assert!(sends(&engine.tick(1_499)).is_empty());
    assert!(first_send(&engine.tick(1_500)).method() == Some(&Method::Invite));

    let trying = response(&invite, 100, "Trying", Some("remote-tag-1"), None, &[]);
    engine.handle_message(trying, REGISTRAR.parse().unwrap(), 1_600);
    assert!(
        sends(&engine.tick(20_000)).is_empty(),
        "any 1xx must stop INVITE retransmissions"
    );

    let ringing = response(&invite, 180, "Ringing", Some("remote-tag-1"), None, &[]);
    let actions = engine.handle_message(ringing, REGISTRAR.parse().unwrap(), 1_700);
    assert!(has_call_state(&actions, CallState::Ringing));

    let early = response(
        &invite,
        183,
        "Session Progress",
        Some("remote-tag-1"),
        Some(("application/sdp", OFFER)),
        &[],
    );
    let actions = engine.handle_message(early, REMOTE.parse().unwrap(), 1_800);
    assert_eq!(engine.call_state(), CallState::Ringing);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::MediaStarted {
            remote,
            early: true,
            sample_rate: 8000,
            ..
        } if remote.port == 5000
    )));

    let ok = response(
        &invite,
        200,
        "OK",
        Some("remote-tag-1"),
        Some(("application/sdp", OFFER)),
        &[("Contact", "<sip:bob@198.51.100.5:5060>")],
    );
    let actions = engine.handle_message(ok, REMOTE.parse().unwrap(), 2_000);
    let ack = first_send(&actions);
    assert_eq!(ack.method(), Some(&Method::Ack));
    assert_eq!(ack.request_uri(), Some("sip:bob@198.51.100.5:5060"));
    assert_eq!(ack.header("CSeq"), Some("1 ACK"));
    assert!(sends(&actions)
        .iter()
        .any(|message| message.request_uri() == Some("sip:bob@198.51.100.5:5060")));
    assert!(has_call_state(&actions, CallState::Active));
    assert!(actions
        .iter()
        .any(|action| matches!(action, EngineAction::MediaStarted { early: false, .. })));
    assert_eq!(engine.call_state(), CallState::Active);

    let bye = request(
        Method::Bye,
        "sip:alice@192.168.1.10:5060",
        "<sip:bob@example.com>;tag=remote-tag-1",
        "<sip:alice@example.com>;tag=local",
        invite.call_id().unwrap(),
        2,
        None,
    );
    let actions = engine.handle_message(bye, REMOTE.parse().unwrap(), 3_000);
    let response = first_send(&actions);
    assert_eq!(response.status_code(), Some(200));
    assert!(has_call_state(&actions, CallState::Idle));
    assert!(actions
        .iter()
        .any(|action| matches!(action, EngineAction::MediaStopped)));
    assert_eq!(engine.call_state(), CallState::Idle);
}

#[test]
fn hold_resume_uses_reinvite_and_dtmf_uses_negotiated_telephone_event() {
    let mut engine = engine();
    register(&mut engine, 0);
    let (invite, call_id) = outgoing_call(&mut engine);
    let ok = response(
        &invite,
        200,
        "OK",
        Some("remote-tag-1"),
        Some(("application/sdp", OFFER)),
        &[("Contact", "<sip:bob@198.51.100.5:5060>")],
    );
    let actions = engine.handle_message(ok, REMOTE.parse().unwrap(), 2_000);
    assert!(has_call_state(&actions, CallState::Active));

    let dtmf = engine.send_dtmf('5').expect("DTMF available");
    match dtmf {
        EngineAction::Dtmf {
            code,
            duration_ms,
            payload_type,
        } => {
            assert_eq!(code, 5);
            assert_eq!(payload_type, 101);
            let packets = DtmfTone::new('5', duration_ms).unwrap().packets(
                1,
                8000,
                0xDEAD_BEEF,
                payload_type,
            );
            assert_eq!(
                packets
                    .iter()
                    .filter(|packet| packet.payload[1] & 0x80 != 0)
                    .count(),
                3
            );
        }
        other => panic!("unexpected DTMF action: {other:?}"),
    }

    let hold_actions = engine.set_held(true, 3_000);
    let reinvite = first_send(&hold_actions);
    assert_eq!(reinvite.method(), Some(&Method::Invite));
    assert!(reinvite.body_string().contains("a=sendonly"));
    assert_eq!(reinvite.header("CSeq"), Some("2 INVITE"));
    assert_eq!(reinvite.request_uri(), Some("sip:bob@198.51.100.5:5060"));
    assert_eq!(engine.call_state(), CallState::Active);

    let hold_ok = response(
        &reinvite,
        200,
        "OK",
        Some("remote-tag-1"),
        Some(("application/sdp", HOLD_ANSWER)),
        &[("Contact", "<sip:bob@198.51.100.5:5060>")],
    );
    let actions = engine.handle_message(hold_ok, REMOTE.parse().unwrap(), 3_100);
    let ack = first_send(&actions);
    assert_eq!(ack.method(), Some(&Method::Ack));
    assert_eq!(ack.header("CSeq"), Some("2 ACK"));
    assert!(has_call_state(&actions, CallState::Hold));
    assert_eq!(engine.call_state(), CallState::Hold);
    assert!(engine.send_dtmf('1').is_none());

    let resume_actions = engine.set_held(false, 4_000);
    let resume = first_send(&resume_actions);
    assert!(resume.body_string().contains("a=sendrecv"));
    assert_eq!(resume.header("CSeq"), Some("3 INVITE"));
    let resume_ok = response(
        &resume,
        200,
        "OK",
        Some("remote-tag-1"),
        Some(("application/sdp", OFFER)),
        &[("Contact", "<sip:bob@198.51.100.5:5060>")],
    );
    let actions = engine.handle_message(resume_ok, REMOTE.parse().unwrap(), 4_100);
    assert!(has_call_state(&actions, CallState::Active));
    assert_eq!(engine.call_state(), CallState::Active);
    assert_eq!(call_id, invite.call_id().unwrap());
}

#[test]
fn invite_401_is_acked_then_retried_with_authorization() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.place_call("bob", 1_000).expect("place call");
    let invite = first_send(&actions);
    let challenge = response(
        &invite,
        401,
        "Unauthorized",
        Some("remote-tag-1"),
        None,
        &[(
            "WWW-Authenticate",
            "Digest realm=\"sip.example.com\", nonce=\"n2\", qop=\"auth\"",
        )],
    );
    let actions = engine.handle_message(challenge, REGISTRAR.parse().unwrap(), 1_100);
    let messages = sends(&actions);
    assert_eq!(messages.len(), 2);
    let ack = &messages[0];
    assert_eq!(ack.method(), Some(&Method::Ack));
    assert_eq!(ack.header("CSeq"), Some("1 ACK"));
    let retried = &messages[1];
    assert_eq!(retried.method(), Some(&Method::Invite));
    assert_eq!(retried.header("CSeq"), Some("2 INVITE"));
    assert_eq!(retried.call_id(), invite.call_id());
    assert!(retried
        .header("Authorization")
        .unwrap()
        .contains("username=\"alice\""));
    assert_ne!(retried.top_via(), invite.top_via());
}

#[test]
fn network_change_forces_a_fresh_registration() {
    let mut engine = engine();
    let initial = register(&mut engine, 0);
    assert!(engine.is_registered());
    let actions = engine.on_network_changed(100);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: false,
            reason
        } if reason == "Network changed"
    )));
    let fresh = first_send(&actions);
    assert_eq!(fresh.method(), Some(&Method::Register));
    assert_eq!(fresh.header("CSeq"), Some("1 REGISTER"));
    assert_ne!(fresh.call_id(), initial.call_id());
    assert!(!engine.is_registered());
}

#[test]
fn unregister_sends_expires_zero_and_reports_offline() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.unregister(100);
    let message = first_send(&actions);
    assert_eq!(message.method(), Some(&Method::Register));
    assert_eq!(message.header("Expires"), Some("0"));
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: false,
            reason
        } if reason == "Unregistered"
    )));
    assert!(!engine.is_registered());

    let challenge = response(
        &message,
        401,
        "Unauthorized",
        None,
        None,
        &[(
            "WWW-Authenticate",
            "Digest realm=\"sip.example.com\", nonce=\"n3\", qop=\"auth\"",
        )],
    );
    let actions = engine.handle_message(challenge, REGISTRAR.parse().unwrap(), 150);
    let retried = first_send(&actions);
    assert_eq!(retried.header("Expires"), Some("0"));
    assert!(retried.header("Authorization").is_some());
    let success = response(&retried, 200, "OK", None, None, &[]);
    assert!(engine
        .handle_message(success, REGISTRAR.parse().unwrap(), 200)
        .is_empty());
}

#[test]
fn registration_timeout_retries_with_backoff_until_it_succeeds() {
    let mut engine = engine();
    let first = first_send(&engine.register(0));
    assert_eq!(first.method(), Some(&Method::Register));

    // Timer F fires: report the timeout, but schedule an automatic retry.
    let actions = engine.tick(32_000);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: false,
            reason
        } if reason == "Registration timeout"
    )));
    // The first backoff step is 5 s, so nothing goes out before it is due.
    assert!(raw_sends(&engine.tick(36_999)).is_empty());
    let retry = first_send(&engine.tick(37_000));
    assert_eq!(retry.method(), Some(&Method::Register));
    assert_eq!(retry.call_id(), first.call_id());

    let success = response(&retry, 200, "OK", None, None, &[("Expires", "600")]);
    let actions = engine.handle_message(success, REGISTRAR.parse().unwrap(), 37_010);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: true,
            ..
        }
    )));
    assert!(engine.is_registered());
}

#[test]
fn registration_5xx_is_retried_but_403_is_not() {
    let mut engine = engine();
    let first = first_send(&engine.register(0));
    let server_error = response(&first, 503, "Service Unavailable", None, None, &[]);
    let actions = engine.handle_message(server_error, REGISTRAR.parse().unwrap(), 50);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::Registration {
            registered: false,
            reason
        } if reason == "Service Unavailable"
    )));
    let retry = first_send(&engine.tick(5_050));
    assert_eq!(retry.method(), Some(&Method::Register));

    // A credential failure is permanent for this account: no retry is queued.
    let forbidden = response(&retry, 403, "Forbidden", None, None, &[]);
    engine.handle_message(forbidden, REGISTRAR.parse().unwrap(), 5_060);
    assert!(raw_sends(&engine.tick(120_000)).is_empty());
}

#[test]
fn udp_keepalive_pings_every_twenty_five_seconds_while_registered() {
    let mut engine = engine();
    register(&mut engine, 0);
    assert!(raw_sends(&engine.tick(25_009)).is_empty());
    assert_eq!(raw_sends(&engine.tick(25_010)), vec![b"\r\n\r\n".to_vec()]);
    assert!(raw_sends(&engine.tick(50_009)).is_empty());
    assert_eq!(raw_sends(&engine.tick(50_010)), vec![b"\r\n\r\n".to_vec()]);
}

#[test]
fn unregister_stops_retries_and_keepalives() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.unregister(100);
    assert_eq!(first_send(&actions).header("Expires"), Some("0"));

    // The de-registration transaction times out, but unregistering never
    // schedules a retry and no keepalive pings follow.
    assert!(raw_sends(&engine.tick(32_100)).is_empty());
    assert!(raw_sends(&engine.tick(200_000)).is_empty());
    assert!(!engine.is_registered());
}

#[test]
fn hangup_before_answer_sends_cancel_and_reports_idle() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.place_call("bob", 1_000).expect("place call");
    let invite = first_send(&actions);
    let actions = engine.hangup_call(1_100);
    let cancel = first_send(&actions);
    assert_eq!(cancel.method(), Some(&Method::Cancel));
    assert_eq!(cancel.header("CSeq"), Some("1 CANCEL"));
    assert_eq!(cancel.top_via(), invite.top_via());
    assert_eq!(cancel.request_uri(), invite.request_uri());
    assert!(has_call_state(&actions, CallState::Idle));
}

#[test]
fn hangup_after_ringing_still_sends_cancel() {
    let mut engine = engine();
    register(&mut engine, 0);
    let (invite, _) = outgoing_call(&mut engine);
    let actions = engine.hangup_call(1_300);
    let cancel = first_send(&actions);
    assert_eq!(cancel.method(), Some(&Method::Cancel));
    assert_eq!(cancel.top_via(), invite.top_via());
    assert_eq!(cancel.header("CSeq"), Some("1 CANCEL"));
    assert!(has_call_state(&actions, CallState::Idle));
}

#[test]
fn timer_b_after_provisional_response_cancels_the_call() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.place_call("bob", 1_000).expect("place call");
    let invite = first_send(&actions);
    let trying = response(&invite, 100, "Trying", Some("remote-tag"), None, &[]);
    engine.handle_message(trying, REGISTRAR.parse().unwrap(), 1_100);
    let ringing = response(&invite, 180, "Ringing", Some("remote-tag"), None, &[]);
    engine.handle_message(ringing, REGISTRAR.parse().unwrap(), 1_200);
    assert!(sends(&engine.tick(20_000)).is_empty());
    let actions = engine.tick(33_000);
    let cancel = first_send(&actions);
    assert_eq!(cancel.method(), Some(&Method::Cancel));
    assert!(has_call_state(&actions, CallState::Idle));
    assert_eq!(engine.call_state(), CallState::Idle);
}

#[test]
fn invite_486_is_acked_and_reported_as_busy() {
    let mut engine = engine();
    register(&mut engine, 0);
    let actions = engine.place_call("bob", 1_000).expect("place call");
    let invite = first_send(&actions);
    let busy = response(&invite, 486, "Busy Here", Some("remote-tag"), None, &[]);
    let actions = engine.handle_message(busy, REGISTRAR.parse().unwrap(), 1_100);
    let ack = first_send(&actions);
    assert_eq!(ack.method(), Some(&Method::Ack));
    assert_eq!(ack.header("CSeq"), Some("1 ACK"));
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::CallState {
            state: CallState::Idle,
            detail,
            ..
        } if detail == "Busy"
    )));
}

#[test]
fn incoming_call_answers_and_hangs_up() {
    let mut engine = engine();
    let invite = request(
        Method::Invite,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-call-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    let actions = engine.handle_message(invite.clone(), REMOTE.parse().unwrap(), 100);
    assert!(has_call_state(&actions, CallState::Incoming));
    let responses = sends(&actions);
    assert!(responses
        .iter()
        .any(|message| message.status_code() == Some(100)));
    assert!(responses
        .iter()
        .any(|message| message.status_code() == Some(180)));

    let actions = engine.answer_call();
    let ok = first_send(&actions);
    assert_eq!(ok.status_code(), Some(200));
    assert!(ok.body_string().contains("a=sendrecv"));
    assert!(has_call_state(&actions, CallState::Active));
    assert!(actions
        .iter()
        .any(|action| matches!(action, EngineAction::MediaStarted { early: false, .. })));
    assert_eq!(engine.call_state(), CallState::Active);

    // A lost ACK makes the caller retransmit the initial INVITE; resend 200.
    let retransmitted = engine.handle_message(invite, REMOTE.parse().unwrap(), 250);
    assert_eq!(first_send(&retransmitted).status_code(), Some(200));

    let ack = request(
        Method::Ack,
        "sip:alice@192.168.1.10:5060",
        "<sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>;tag=local",
        "incoming-call-1",
        7,
        None,
    );
    assert!(engine
        .handle_message(ack, REMOTE.parse().unwrap(), 300)
        .is_empty());

    let actions = engine.hangup_call(400);
    let bye = first_send(&actions);
    assert_eq!(bye.method(), Some(&Method::Bye));
    assert!(has_call_state(&actions, CallState::Idle));
}

#[test]
fn incoming_late_offer_invite_completes_with_sdp_in_ack() {
    let mut engine = engine();
    // A late-offer INVITE has no SDP body: we answer with our own offer.
    let invite = request(
        Method::Invite,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-late-1",
        7,
        None,
    );
    let actions = engine.handle_message(invite, REMOTE.parse().unwrap(), 100);
    assert!(has_call_state(&actions, CallState::Incoming));
    let responses = sends(&actions);
    let trying = responses
        .iter()
        .find(|message| message.status_code() == Some(100))
        .expect("100 Trying");
    // RFC 3261 §8.2.6.2: the Trying To header carries no tag.
    assert!(!trying.header("To").unwrap().contains(";tag="));
    assert!(responses
        .iter()
        .any(|message| message.status_code() == Some(180)));

    let actions = engine.answer_call();
    let ok = first_send(&actions);
    assert_eq!(ok.status_code(), Some(200));
    assert!(ok.body_string().contains("v=0"));
    assert!(ok.body_string().contains("a=sendrecv"));
    assert!(has_call_state(&actions, CallState::Active));
    assert!(
        !actions
            .iter()
            .any(|action| matches!(action, EngineAction::MediaStarted { .. })),
        "late-offer media must wait for the ACK answer"
    );

    // The remote's SDP answer arrives in the ACK, where media starts.
    let ack = request(
        Method::Ack,
        "sip:alice@192.168.1.10:5060",
        "<sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>;tag=local",
        "incoming-late-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    let actions = engine.handle_message(ack, REMOTE.parse().unwrap(), 300);
    assert!(actions.iter().any(|action| matches!(
        action,
        EngineAction::MediaStarted {
            early: false,
            remote,
            ..
        } if remote.port == 5000
    )));
}

#[test]
fn incoming_answer_200_ok_carries_the_registered_nat_contact() {
    let mut engine = engine();
    let actions = engine.register(0);
    let first = first_send(&actions);
    let mut success = response(&first, 200, "OK", None, None, &[("Expires", "600")]);
    success.set_header(
        "Via",
        format!(
            "{};received=203.0.113.77;rport=62000",
            first.top_via().unwrap()
        ),
    );
    engine.handle_message(success, REGISTRAR.parse().unwrap(), 10);

    let invite = request(
        Method::Invite,
        "sip:alice@203.0.113.77:62000",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-nat-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    engine.handle_message(invite, REMOTE.parse().unwrap(), 100);
    let ok = first_send(&engine.answer_call());
    assert_eq!(ok.status_code(), Some(200));
    // The ACK and BYE must route back to the NAT-mapped binding, not the LAN IP.
    assert!(ok
        .header("Contact")
        .unwrap()
        .contains("sip:alice@203.0.113.77:62000"));
}

#[test]
fn incoming_call_router_bye_ends_the_call() {
    let mut engine = engine();
    let invite = request(
        Method::Invite,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-bye-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    engine.handle_message(invite, REMOTE.parse().unwrap(), 100);
    let ok = first_send(&engine.answer_call());
    assert_eq!(ok.status_code(), Some(200));

    let ack = request(
        Method::Ack,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>;tag=local",
        "incoming-bye-1",
        7,
        None,
    );
    assert!(engine
        .handle_message(ack, REMOTE.parse().unwrap(), 200)
        .is_empty());

    let bye = request(
        Method::Bye,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>;tag=local",
        "incoming-bye-1",
        8,
        None,
    );
    let actions = engine.handle_message(bye, REMOTE.parse().unwrap(), 300);
    assert!(sends(&actions)
        .iter()
        .any(|message| message.status_code() == Some(200)));
    assert!(has_call_state(&actions, CallState::Idle));
    assert_eq!(engine.call_state(), CallState::Idle);
}

#[test]
fn incoming_cancel_reports_missed_and_clears_the_call() {
    let mut engine = engine();
    let invite = request(
        Method::Invite,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-cancel-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    let actions = engine.handle_message(invite, REMOTE.parse().unwrap(), 100);
    assert!(has_call_state(&actions, CallState::Incoming));

    let cancel = request(
        Method::Cancel,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-cancel-1",
        7,
        None,
    );
    let actions = engine.handle_message(cancel, REMOTE.parse().unwrap(), 150);
    let responses = sends(&actions);
    assert!(responses
        .iter()
        .any(|message| message.status_code() == Some(200)));
    assert!(responses
        .iter()
        .any(|message| message.status_code() == Some(487)));
    assert!(has_call_state(&actions, CallState::Idle));
    assert_eq!(engine.call_state(), CallState::Idle);
}

#[test]
fn incoming_hangup_sends_603_decline() {
    let mut engine = engine();
    let invite = request(
        Method::Invite,
        "sip:alice@192.168.1.10:5060",
        "\"Bob\" <sip:bob@example.com>;tag=remote-tag",
        "<sip:alice@example.com>",
        "incoming-decline-1",
        7,
        Some(("application/sdp", OFFER)),
    );
    engine.handle_message(invite, REMOTE.parse().unwrap(), 100);

    let actions = engine.hangup_call(150);
    let decline = first_send(&actions);
    assert_eq!(decline.status_code(), Some(603));
    assert!(has_call_state(&actions, CallState::Idle));
    assert_eq!(engine.call_state(), CallState::Idle);
}
