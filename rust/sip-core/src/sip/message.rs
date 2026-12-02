//! Minimal RFC 3261 message parser and serializer.
//!
//! Only one message per buffer is parsed. That is what UDP gives us; the TCP
//! transport in phase 2 feeds complete frames to this module.

use std::fmt;
use std::str;

/// Upper bound for a SIP message accepted from the network.
pub const MAX_MESSAGE_SIZE: usize = 64 * 1024;
/// Upper bound for a message body (SDP is tiny, but do not trust the wire).
pub const MAX_BODY_SIZE: usize = 32 * 1024;
const MAX_HEADER_LINES: usize = 128;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Method {
    Register,
    Invite,
    Ack,
    Cancel,
    Bye,
    Options,
    Info,
    Update,
    Refer,
    Notify,
    Subscribe,
    Prack,
    Extension(String),
}

impl Method {
    pub fn as_str(&self) -> &str {
        match self {
            Method::Register => "REGISTER",
            Method::Invite => "INVITE",
            Method::Ack => "ACK",
            Method::Cancel => "CANCEL",
            Method::Bye => "BYE",
            Method::Options => "OPTIONS",
            Method::Info => "INFO",
            Method::Update => "UPDATE",
            Method::Refer => "REFER",
            Method::Notify => "NOTIFY",
            Method::Subscribe => "SUBSCRIBE",
            Method::Prack => "PRACK",
            Method::Extension(value) => value,
        }
    }

    pub fn from_token(token: &str) -> Self {
        match token.to_ascii_uppercase().as_str() {
            "REGISTER" => Method::Register,
            "INVITE" => Method::Invite,
            "ACK" => Method::Ack,
            "CANCEL" => Method::Cancel,
            "BYE" => Method::Bye,
            "OPTIONS" => Method::Options,
            "INFO" => Method::Info,
            "UPDATE" => Method::Update,
            "REFER" => Method::Refer,
            "NOTIFY" => Method::Notify,
            "SUBSCRIBE" => Method::Subscribe,
            "PRACK" => Method::Prack,
            _ => Method::Extension(token.to_string()),
        }
    }
}

impl fmt::Display for Method {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StartLine {
    Request { method: Method, uri: String },
    Response { code: u16, reason: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CSeq {
    pub number: u32,
    pub method: Method,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SipMessage {
    pub start: StartLine,
    headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseError {
    pub offset: usize,
    pub message: String,
}

impl ParseError {
    fn new(offset: usize, message: impl Into<String>) -> Self {
        Self {
            offset,
            message: message.into(),
        }
    }
}

impl fmt::Display for ParseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "SIP parse error at byte {}: {}",
            self.offset, self.message
        )
    }
}

impl std::error::Error for ParseError {}

impl SipMessage {
    pub fn request(method: Method, uri: impl Into<String>) -> Self {
        Self {
            start: StartLine::Request {
                method,
                uri: uri.into(),
            },
            headers: Vec::new(),
            body: Vec::new(),
        }
    }

    pub fn response(code: u16, reason: impl Into<String>) -> Self {
        Self {
            start: StartLine::Response {
                code,
                reason: reason.into(),
            },
            headers: Vec::new(),
            body: Vec::new(),
        }
    }

    pub fn is_request(&self) -> bool {
        matches!(self.start, StartLine::Request { .. })
    }

    pub fn is_response(&self) -> bool {
        matches!(self.start, StartLine::Response { .. })
    }

    pub fn method(&self) -> Option<&Method> {
        match &self.start {
            StartLine::Request { method, .. } => Some(method),
            StartLine::Response { .. } => None,
        }
    }

    pub fn request_uri(&self) -> Option<&str> {
        match &self.start {
            StartLine::Request { uri, .. } => Some(uri),
            StartLine::Response { .. } => None,
        }
    }

    pub fn status_code(&self) -> Option<u16> {
        match self.start {
            StartLine::Response { code, .. } => Some(code),
            StartLine::Request { .. } => None,
        }
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn headers(&self, name: &str) -> Vec<&str> {
        self.headers
            .iter()
            .filter(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
            .collect()
    }

    pub fn header_count(&self, name: &str) -> usize {
        self.headers
            .iter()
            .filter(|(key, _)| key.eq_ignore_ascii_case(name))
            .count()
    }

    pub fn iter_headers(&self) -> impl Iterator<Item = (&str, &str)> {
        self.headers
            .iter()
            .map(|(key, value)| (key.as_str(), value.as_str()))
    }

    /// Replaces every existing occurrence, keeping the position of the first.
    pub fn set_header(&mut self, name: &str, value: impl Into<String>) {
        let canonical = canonical_header_name(name);
        let value = value.into();
        let mut replaced = false;
        self.headers.retain_mut(|(key, existing)| {
            if key.eq_ignore_ascii_case(&canonical) {
                if replaced {
                    false
                } else {
                    *existing = value.clone();
                    replaced = true;
                    true
                }
            } else {
                true
            }
        });
        if !replaced {
            self.headers.push((canonical, value));
        }
    }

    pub fn add_header(&mut self, name: &str, value: impl Into<String>) {
        self.headers
            .push((canonical_header_name(name), value.into()));
    }

    pub fn remove_header(&mut self, name: &str) {
        self.headers
            .retain(|(key, _)| !key.eq_ignore_ascii_case(name));
    }

    pub fn body_string(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    pub fn cseq(&self) -> Option<CSeq> {
        let value = self.header("CSeq")?;
        let mut parts = value.split_whitespace();
        let number = parts.next()?.parse::<u32>().ok()?;
        let method = Method::from_token(parts.next()?);
        Some(CSeq { number, method })
    }

    pub fn call_id(&self) -> Option<&str> {
        self.header("Call-ID")
    }

    pub fn content_type(&self) -> Option<&str> {
        self.header("Content-Type")
    }

    /// Returns the topmost Via value (the one this UAS/UAC added).
    pub fn top_via(&self) -> Option<&str> {
        self.header("Via")
    }

    pub fn parse(input: &[u8]) -> Result<Self, ParseError> {
        if input.len() > MAX_MESSAGE_SIZE {
            return Err(ParseError::new(0, "message too large"));
        }

        let (head_end, body_start) = find_header_end(input)
            .ok_or_else(|| ParseError::new(0, "missing blank line after headers"))?;
        let head = str::from_utf8(&input[..head_end])
            .map_err(|_| ParseError::new(0, "headers are not valid UTF-8"))?;

        let mut lines: Vec<String> = Vec::new();
        for raw in head.split('\n') {
            let line = raw.strip_suffix('\r').unwrap_or(raw);
            if line.starts_with(' ') || line.starts_with('\t') {
                let Some(last) = lines.last_mut() else {
                    return Err(ParseError::new(0, "folded header without a header"));
                };
                last.push(' ');
                last.push_str(line.trim());
            } else {
                lines.push(line.to_string());
            }
        }
        if lines.is_empty() {
            return Err(ParseError::new(0, "empty message"));
        }
        if lines.len() > MAX_HEADER_LINES + 1 {
            return Err(ParseError::new(0, "too many headers"));
        }

        let start = parse_start_line(&lines[0])?;
        let mut headers = Vec::with_capacity(lines.len().saturating_sub(1));
        for line in &lines[1..] {
            if line.is_empty() {
                continue;
            }
            let Some((name, value)) = line.split_once(':') else {
                return Err(ParseError::new(0, "malformed header"));
            };
            let name = name.trim();
            if name.is_empty() || name.bytes().any(|b| b.is_ascii_control() || b == b' ') {
                return Err(ParseError::new(0, "invalid header name"));
            }
            headers.push((canonical_header_name(name), value.trim().to_string()));
        }

        let body_rest = &input[body_start..];
        let content_length = headers
            .iter()
            .find(|(name, _)| name.eq_ignore_ascii_case("Content-Length"))
            .and_then(|(_, value)| value.trim().parse::<usize>().ok());

        let body = if let Some(length) = content_length {
            if length > MAX_BODY_SIZE {
                return Err(ParseError::new(0, "body too large"));
            }
            if body_rest.len() < length {
                return Err(ParseError::new(
                    body_start,
                    "body shorter than Content-Length",
                ));
            }
            body_rest[..length].to_vec()
        } else {
            if body_rest.len() > MAX_BODY_SIZE {
                return Err(ParseError::new(0, "body too large"));
            }
            body_rest.to_vec()
        };

        Ok(Self {
            start,
            headers,
            body,
        })
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(256 + self.body.len());
        match &self.start {
            StartLine::Request { method, uri } => {
                out.extend_from_slice(method.as_str().as_bytes());
                out.push(b' ');
                out.extend_from_slice(uri.as_bytes());
                out.extend_from_slice(b" SIP/2.0\r\n");
            }
            StartLine::Response { code, reason } => {
                out.extend_from_slice(b"SIP/2.0 ");
                out.extend_from_slice(code.to_string().as_bytes());
                out.push(b' ');
                out.extend_from_slice(reason.as_bytes());
                out.extend_from_slice(b"\r\n");
            }
        }
        for (name, value) in &self.headers {
            if name.eq_ignore_ascii_case("Content-Length") {
                continue;
            }
            out.extend_from_slice(name.as_bytes());
            out.extend_from_slice(b": ");
            out.extend_from_slice(value.as_bytes());
            out.extend_from_slice(b"\r\n");
        }
        out.extend_from_slice(b"Content-Length: ");
        out.extend_from_slice(self.body.len().to_string().as_bytes());
        out.extend_from_slice(b"\r\n\r\n");
        out.extend_from_slice(&self.body);
        out
    }
}

fn parse_start_line(line: &str) -> Result<StartLine, ParseError> {
    let line = line.trim();
    if let Some(rest) = line.strip_prefix("SIP/2.0 ") {
        let mut parts = rest.splitn(2, ' ');
        let code = parts
            .next()
            .and_then(|value| value.parse::<u16>().ok())
            .filter(|code| (100..=699).contains(code))
            .ok_or_else(|| ParseError::new(0, "invalid status code"))?;
        let reason = parts.next().unwrap_or("").trim().to_string();
        return Ok(StartLine::Response { code, reason });
    }

    let mut parts = line.splitn(3, ' ');
    let method = parts
        .next()
        .filter(|value| !value.is_empty())
        .ok_or_else(|| ParseError::new(0, "missing method"))?;
    let uri = parts
        .next()
        .filter(|value| !value.is_empty())
        .ok_or_else(|| ParseError::new(0, "missing request URI"))?;
    let version = parts
        .next()
        .ok_or_else(|| ParseError::new(0, "missing SIP version"))?;
    if version != "SIP/2.0" {
        return Err(ParseError::new(0, "unsupported SIP version"));
    }
    Ok(StartLine::Request {
        method: Method::from_token(method),
        uri: uri.to_string(),
    })
}

fn find_header_end(input: &[u8]) -> Option<(usize, usize)> {
    let mut index = 0;
    while index + 1 < input.len() {
        if input[index] == b'\r'
            && input[index + 1] == b'\n'
            && input.get(index + 2) == Some(&b'\r')
            && input.get(index + 3) == Some(&b'\n')
        {
            return Some((index, index + 4));
        }
        if input[index] == b'\n' && input[index + 1] == b'\n' {
            return Some((index, index + 2));
        }
        index += 1;
    }
    None
}

/// Expands RFC 3261 compact header names and fixes the casing of known names.
fn canonical_header_name(name: &str) -> String {
    let lower = name.trim().to_ascii_lowercase();
    match lower.as_str() {
        "v" | "via" => "Via",
        "f" | "from" => "From",
        "t" | "to" => "To",
        "i" | "call-id" => "Call-ID",
        "m" | "contact" => "Contact",
        "l" | "content-length" => "Content-Length",
        "c" | "content-type" => "Content-Type",
        "e" | "content-encoding" => "Content-Encoding",
        "s" | "subject" => "Subject",
        "k" | "supported" => "Supported",
        "o" | "event" => "Event",
        "r" | "refer-to" => "Refer-To",
        "b" | "referred-by" => "Referred-By",
        "cseq" => "CSeq",
        "max-forwards" => "Max-Forwards",
        "expires" => "Expires",
        "user-agent" => "User-Agent",
        "allow" => "Allow",
        "route" => "Route",
        "record-route" => "Record-Route",
        "www-authenticate" => "WWW-Authenticate",
        "proxy-authenticate" => "Proxy-Authenticate",
        "authorization" => "Authorization",
        "proxy-authorization" => "Proxy-Authorization",
        "reason" => "Reason",
        "server" => "Server",
        "retry-after" => "Retry-After",
        "min-expires" => "Min-Expires",
        _ => return name.trim().to_string(),
    }
    .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_request_with_compact_headers_and_folding() {
        let raw = b"INVITE sip:bob@example.com SIP/2.0\r\n\
v: SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bK1;rport\r\n\
f: \"Alice A\" <sip:alice@example.com>;tag=abc\r\n\
t: <sip:bob@example.com>\r\n\
i: 12345@example.com\r\n\
CSeq: 7 INVITE\r\n\
m: <sip:alice@192.0.2.10:5060>\r\n\
Content-Type: application/sdp\r\n\
Content-Length: 9\r\n\
\r\n\
v=0\r\n\na=1";
        let message = SipMessage::parse(raw).unwrap();
        assert!(message.is_request());
        assert_eq!(message.method(), Some(&Method::Invite));
        assert_eq!(message.request_uri(), Some("sip:bob@example.com"));
        assert_eq!(
            message.top_via().unwrap(),
            "SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bK1;rport"
        );
        assert_eq!(message.call_id(), Some("12345@example.com"));
        assert_eq!(
            message.header("contact"),
            Some("<sip:alice@192.0.2.10:5060>")
        );
        assert_eq!(
            message.cseq(),
            Some(CSeq {
                number: 7,
                method: Method::Invite
            })
        );
        assert_eq!(message.body.len(), 9);
        assert_eq!(message.body_string(), "v=0\r\n\na=1");
    }

    #[test]
    fn parses_response_and_missing_body() {
        let raw = b"SIP/2.0 407 Proxy Authentication Required\r\n\
Via: SIP/2.0/UDP 192.0.2.1:5060;branch=z9hG4bK\r\n\
From: <sip:a@b>;tag=1\r\n\
To: <sip:a@b>;tag=2\r\n\
Call-ID: x\r\n\
CSeq: 1 REGISTER\r\n\
Proxy-Authenticate: Digest realm=\"b\", nonce=\"n\"\r\n\
Content-Length: 0\r\n\r\n";
        let message = SipMessage::parse(raw).unwrap();
        assert_eq!(message.status_code(), Some(407));
        assert_eq!(
            message.header("proxy-authenticate"),
            Some("Digest realm=\"b\", nonce=\"n\"")
        );
        assert!(message.headers("Via").len() == 1);
        assert_eq!(message.to_bytes(), raw);
    }

    #[test]
    fn round_trips_and_calculates_content_length() {
        let raw = b"SIP/2.0 200 OK\r\nVia: SIP/2.0/TCP h;branch=z\r\nContent-Length: 4\r\n\r\nbody";
        let message = SipMessage::parse(raw).unwrap();
        assert_eq!(message.body_string(), "body");
        let built = SipMessage::parse(&message.to_bytes()).unwrap();
        assert_eq!(built, message);
    }

    #[test]
    fn rejects_truncated_body_and_huge_messages() {
        let raw = b"INVITE sip:b@c SIP/2.0\r\nVia: SIP/2.0/UDP h;branch=x\r\nContent-Length: 100\r\n\r\nshort";
        assert!(SipMessage::parse(raw).is_err());
        let huge = vec![b'x'; MAX_MESSAGE_SIZE + 1];
        assert!(SipMessage::parse(&huge).is_err());
    }

    #[test]
    fn set_header_replaces_all_and_preserves_case_insensitive_lookup() {
        let mut message = SipMessage::request(Method::Register, "sip:example.com");
        message.add_header("via", "one");
        message.add_header("Via", "two");
        message.set_header("VIA", "three");
        assert_eq!(message.headers("via"), vec!["three"]);
        assert_eq!(message.header_count("Via"), 1);
    }

    #[test]
    fn rejects_malformed_start_line() {
        assert!(SipMessage::parse(b"INVITE sip:b@c\r\n\r\n").is_err());
        assert!(SipMessage::parse(b"SIP/2.0 999 Nope\r\n\r\n").is_err());
        assert!(SipMessage::parse(b"SIP/2.0 200 OK\r\nBad Header: x\r\n\r\n").is_err());
    }
}
