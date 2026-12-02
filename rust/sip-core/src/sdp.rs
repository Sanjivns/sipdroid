//! SDP offer/answer handling for a single audio stream.
//!
//! Supports the two static G.711 codecs, telephone-event, ptime and the four
//! RFC 3264 direction attributes. Unknown SDP lines are ignored so carrier
//! offers with extra attributes still work.

use std::fmt;
use std::net::IpAddr;

use crate::codec::{Codec, CodecPreference};
use crate::rtp::RtpEndpoint;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Direction {
    SendRecv,
    SendOnly,
    RecvOnly,
    Inactive,
}

impl Direction {
    pub fn flip(self) -> Self {
        match self {
            Direction::SendRecv => Direction::SendRecv,
            Direction::SendOnly => Direction::RecvOnly,
            Direction::RecvOnly => Direction::SendOnly,
            Direction::Inactive => Direction::Inactive,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Direction::SendRecv => "sendrecv",
            Direction::SendOnly => "sendonly",
            Direction::RecvOnly => "recvonly",
            Direction::Inactive => "inactive",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "sendrecv" => Some(Direction::SendRecv),
            "sendonly" => Some(Direction::SendOnly),
            "recvonly" => Some(Direction::RecvOnly),
            "inactive" => Some(Direction::Inactive),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MediaDescription {
    pub kind: String,
    pub port: u16,
    pub protocol: String,
    pub formats: Vec<String>,
    pub connection: Option<IpAddr>,
    pub attributes: Vec<(String, Option<String>)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Sdp {
    pub origin: Option<String>,
    pub session_name: String,
    pub connection: Option<IpAddr>,
    pub session_attributes: Vec<(String, Option<String>)>,
    pub media: Vec<MediaDescription>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NegotiatedSdp {
    pub endpoint: RtpEndpoint,
    pub codec: Codec,
    pub dtmf_payload_type: Option<u8>,
    /// Direction from the remote endpoint's perspective.
    pub direction: Direction,
    pub ptime: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SdpError(pub String);

impl fmt::Display for SdpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for SdpError {}

impl Sdp {
    pub fn parse(text: &str) -> Result<Self, SdpError> {
        let mut sdp = Self {
            origin: None,
            session_name: String::new(),
            connection: None,
            session_attributes: Vec::new(),
            media: Vec::new(),
        };
        for raw_line in text.lines() {
            let line = raw_line.trim_end_matches('\r');
            if line.is_empty() {
                continue;
            }
            let Some((key, value)) = line.split_once('=') else {
                continue;
            };
            let value = value.trim();
            match key {
                "v" => {
                    if value != "0" {
                        return Err(SdpError(format!("unsupported SDP version {value}")));
                    }
                }
                "o" => sdp.origin = Some(value.to_string()),
                "s" => sdp.session_name = value.to_string(),
                "c" => {
                    let connection = parse_connection(value);
                    match sdp.media.last_mut() {
                        Some(media) => media.connection = connection,
                        None => sdp.connection = connection,
                    }
                }
                "m" => {
                    let media = parse_media(value)?;
                    sdp.media.push(media);
                }
                "a" => {
                    let attribute = parse_attribute(value);
                    match sdp.media.last_mut() {
                        Some(media) => media.attributes.push(attribute),
                        None => sdp.session_attributes.push(attribute),
                    }
                }
                _ => {}
            }
        }
        if sdp.session_name.is_empty() {
            sdp.session_name = "-".to_string();
        }
        Ok(sdp)
    }

    pub fn audio(&self) -> Option<&MediaDescription> {
        self.media
            .iter()
            .find(|media| media.kind.eq_ignore_ascii_case("audio"))
    }

    pub fn direction(&self) -> Direction {
        if let Some(media) = self.audio() {
            for (key, _) in &media.attributes {
                if let Some(direction) = Direction::parse(key) {
                    return direction;
                }
            }
        }
        for (key, _) in &self.session_attributes {
            if let Some(direction) = Direction::parse(key) {
                return direction;
            }
        }
        Direction::SendRecv
    }

    pub fn ptime(&self) -> u32 {
        self.audio()
            .and_then(|media| attribute(&media.attributes, "ptime"))
            .and_then(|value| value.parse::<u32>().ok())
            .filter(|value| (10..=40).contains(value))
            .unwrap_or(20)
    }

    pub fn endpoint(&self, fallback_ip: Option<IpAddr>) -> Option<RtpEndpoint> {
        let media = self.audio()?;
        if media.port == 0 {
            return None;
        }
        let mut ip = media.connection.or(self.connection).or(fallback_ip)?;
        if ip.is_unspecified() {
            ip = fallback_ip?;
        }
        Some(RtpEndpoint {
            ip,
            port: media.port,
        })
    }

    pub fn negotiate(&self, fallback_ip: Option<IpAddr>) -> Option<NegotiatedSdp> {
        self.negotiate_with(fallback_ip, CodecPreference::Auto)
    }

    pub fn negotiate_with(
        &self,
        fallback_ip: Option<IpAddr>,
        preference: CodecPreference,
    ) -> Option<NegotiatedSdp> {
        let media = self.audio()?;
        let endpoint = self.endpoint(fallback_ip)?;
        let codec = media.formats.iter().find_map(|format| {
            let payload_type = format.parse::<u8>().ok()?;
            let codec = match rtpmap(media, payload_type) {
                Some((name, 8_000)) => Codec::from_name(name),
                Some(_) => None,
                None => Codec::from_payload_type(payload_type),
            }?;
            // Only static payload types are emitted by this engine.
            let allowed = codec.payload_type() == payload_type && preference.allows(codec);
            allowed.then_some(codec)
        })?;
        let dtmf_payload_type = media.formats.iter().find_map(|format| {
            let payload_type = format.parse::<u8>().ok()?;
            let (name, rate) = rtpmap(media, payload_type)?;
            (name.eq_ignore_ascii_case("telephone-event") && rate == 8_000).then_some(payload_type)
        });
        Some(NegotiatedSdp {
            endpoint,
            codec,
            dtmf_payload_type,
            direction: self.direction(),
            ptime: self.ptime(),
        })
    }
}

/// Builds an offer advertising PCMA, PCMU and RFC 2833 telephone-event.
pub fn build_offer(local: RtpEndpoint, session_id: u64, direction: Direction) -> String {
    let codecs = CodecPreference::Auto.offered();
    build_offer_with_codecs(local, session_id, direction, codecs)
}

/// Builds an offer advertising the requested codecs and RFC 2833 telephone-event.
pub fn build_offer_with_codecs(
    local: RtpEndpoint,
    session_id: u64,
    direction: Direction,
    codecs: &[Codec],
) -> String {
    let ip_version = ip_version(local.ip);
    let selected = if codecs.is_empty() {
        &[Codec::Pcma, Codec::Pcmu][..]
    } else {
        codecs
    };
    let mut formats = String::new();
    let mut attributes = String::new();
    for codec in selected {
        formats.push_str(&format!("{} ", codec.payload_type()));
        attributes.push_str(&format!(
            "a=rtpmap:{} {}/8000\r\n",
            codec.payload_type(),
            codec.name()
        ));
    }
    formats.push_str("101");
    format!(
        "v=0\r\n\
o=- {session_id} 1 IN IP{ip_version} {}\r\n\
s=Sipdroid\r\n\
c=IN IP{ip_version} {}\r\n\
t=0 0\r\n\
m=audio {} RTP/AVP {formats}\r\n\
{attributes}\
a=rtpmap:101 telephone-event/8000\r\n\
a=fmtp:101 0-16\r\n\
a=ptime:20\r\n\
a={}\r\n",
        local.ip,
        local.ip,
        local.port,
        direction.as_str()
    )
}

/// Builds an answer or re-INVITE offer with exactly one audio codec.
pub fn build_answer(
    local: RtpEndpoint,
    session_id: u64,
    codec: Codec,
    dtmf_payload_type: Option<u8>,
    direction: Direction,
) -> String {
    let ip_version = ip_version(local.ip);
    let mut formats = format!("{}", codec.payload_type());
    let mut attributes = format!(
        "a=rtpmap:{} {}/8000\r\n",
        codec.payload_type(),
        codec.name()
    );
    if let Some(payload_type) = dtmf_payload_type {
        formats.push_str(&format!(" {payload_type}"));
        attributes.push_str(&format!(
            "a=rtpmap:{payload_type} telephone-event/8000\r\n\
a=fmtp:{payload_type} 0-16\r\n"
        ));
    }
    format!(
        "v=0\r\n\
o=- {session_id} 1 IN IP{ip_version} {}\r\n\
s=Sipdroid\r\n\
c=IN IP{ip_version} {}\r\n\
t=0 0\r\n\
m=audio {} RTP/AVP {formats}\r\n\
{attributes}\
a=ptime:20\r\n\
a={}\r\n",
        local.ip,
        local.ip,
        local.port,
        direction.as_str()
    )
}

fn parse_media(value: &str) -> Result<MediaDescription, SdpError> {
    let mut parts = value.split_whitespace();
    let kind = parts
        .next()
        .ok_or_else(|| SdpError("m= line has no media kind".into()))?;
    let port = parts
        .next()
        .and_then(|value| value.split('/').next())
        .and_then(|value| value.parse::<u16>().ok())
        .ok_or_else(|| SdpError("m= line has an invalid port".into()))?;
    let protocol = parts.next().unwrap_or("RTP/AVP").to_string();
    let formats = parts.map(str::to_string).collect();
    Ok(MediaDescription {
        kind: kind.to_ascii_lowercase(),
        port,
        protocol,
        formats,
        connection: None,
        attributes: Vec::new(),
    })
}

fn parse_connection(value: &str) -> Option<IpAddr> {
    let mut parts = value.split_whitespace();
    let _nettype = parts.next()?;
    let _addrtype = parts.next()?;
    let address = parts.next()?;
    address.split('/').next()?.parse().ok()
}

fn parse_attribute(value: &str) -> (String, Option<String>) {
    match value.split_once(':') {
        Some((key, value)) => (
            key.trim().to_ascii_lowercase(),
            Some(value.trim().to_string()),
        ),
        None => (value.trim().to_ascii_lowercase(), None),
    }
}

fn attribute<'a>(attributes: &'a [(String, Option<String>)], name: &str) -> Option<&'a str> {
    attributes
        .iter()
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .and_then(|(_, value)| value.as_deref())
}

fn rtpmap(media: &MediaDescription, payload_type: u8) -> Option<(&str, u32)> {
    media.attributes.iter().find_map(|(key, value)| {
        if !key.eq_ignore_ascii_case("rtpmap") {
            return None;
        }
        let (number, rest) = value.as_deref()?.split_once(' ')?;
        if number.trim().parse::<u8>().ok() != Some(payload_type) {
            return None;
        }
        let (name, rate) = rest.trim().split_once('/')?;
        let rate = rate.split('/').next()?.parse::<u32>().ok()?;
        Some((name, rate))
    })
}

fn ip_version(ip: IpAddr) -> u8 {
    if ip.is_ipv4() {
        4
    } else {
        6
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    const OFFER: &str = "v=0\r\n\
o=- 1 1 IN IP4 192.0.2.1\r\n\
s=-\r\n\
c=IN IP4 203.0.113.9\r\n\
t=0 0\r\n\
m=audio 49170 RTP/AVP 8 0 101\r\n\
a=rtpmap:8 PCMA/8000\r\n\
a=rtpmap:0 PCMU/8000\r\n\
a=rtpmap:101 telephone-event/8000\r\n\
a=fmtp:101 0-16\r\n\
a=ptime:20\r\n\
a=sendrecv\r\n";

    #[test]
    fn negotiates_pcma_and_dtmf() {
        let sdp = Sdp::parse(OFFER).unwrap();
        let negotiated = sdp.negotiate(None).unwrap();
        assert_eq!(negotiated.codec, Codec::Pcma);
        assert_eq!(negotiated.dtmf_payload_type, Some(101));
        assert_eq!(negotiated.endpoint.port, 49170);
        assert_eq!(
            negotiated.endpoint.ip,
            "203.0.113.9".parse::<IpAddr>().unwrap()
        );
        assert_eq!(negotiated.direction, Direction::SendRecv);
        assert_eq!(negotiated.ptime, 20);
    }

    #[test]
    fn selects_pcmu_when_it_is_the_only_supported_codec() {
        let offer = OFFER.replace("m=audio 49170 RTP/AVP 8 0 101", "m=audio 4000 RTP/AVP 0");
        let sdp = Sdp::parse(&offer).unwrap();
        let negotiated = sdp.negotiate(None).unwrap();
        assert_eq!(negotiated.codec, Codec::Pcmu);
        assert_eq!(negotiated.dtmf_payload_type, None);
    }

    #[test]
    fn media_connection_overrides_session_and_zero_uses_fallback() {
        let offer = OFFER.replace(
            "m=audio 49170 RTP/AVP 8 0 101",
            "m=audio 49170 RTP/AVP 8\r\nc=IN IP4 0.0.0.0",
        );
        let sdp = Sdp::parse(&offer).unwrap();
        let fallback: IpAddr = "198.51.100.7".parse().unwrap();
        assert_eq!(sdp.endpoint(Some(fallback)).unwrap().ip, fallback);
    }

    #[test]
    fn rejects_media_port_zero_and_bad_version() {
        let held = OFFER.replace("m=audio 49170", "m=audio 0");
        let sdp = Sdp::parse(&held).unwrap();
        assert!(sdp.negotiate(None).is_none());
        assert!(Sdp::parse("v=1\r\nm=audio 1 RTP/AVP 8\r\n").is_err());
    }

    #[test]
    fn parses_directions_and_flips_them() {
        assert_eq!(Direction::parse("sendonly"), Some(Direction::SendOnly));
        assert_eq!(Direction::SendOnly.flip(), Direction::RecvOnly);
        assert_eq!(Direction::Inactive.flip(), Direction::Inactive);
        let hold = OFFER.replace("a=sendrecv", "a=sendonly");
        assert_eq!(Sdp::parse(&hold).unwrap().direction(), Direction::SendOnly);
    }

    #[test]
    fn generated_offer_is_parseable_and_contains_all_codecs() {
        let local = RtpEndpoint {
            ip: "192.168.1.10".parse().unwrap(),
            port: 4000,
        };
        let text = build_offer(local, 42, Direction::SendRecv);
        let sdp = Sdp::parse(&text).unwrap();
        assert_eq!(sdp.audio().unwrap().port, 4000);
        let negotiated = sdp.negotiate(None).unwrap();
        assert_eq!(negotiated.codec, Codec::Pcma);
        assert_eq!(negotiated.dtmf_payload_type, Some(101));
    }

    #[test]
    fn generated_answer_uses_one_codec_and_direction() {
        let local = RtpEndpoint {
            ip: Ipv4Addr::new(10, 0, 0, 2).into(),
            port: 5000,
        };
        let text = build_answer(local, 7, Codec::Pcmu, Some(101), Direction::SendOnly);
        let sdp = Sdp::parse(&text).unwrap();
        assert_eq!(sdp.audio().unwrap().formats, vec!["0", "101"]);
        assert_eq!(sdp.direction(), Direction::SendOnly);
        let negotiated = sdp.negotiate(None).unwrap();
        assert_eq!(negotiated.codec, Codec::Pcmu);
    }

    #[test]
    fn ignores_unknown_lines_and_session_direction() {
        let text = "v=0\r\ns=x\r\nc=IN IP4 1.2.3.4\r\na=inactive\r\nm=audio 1234 RTP/AVP 8\r\nx=unknown\r\n";
        let sdp = Sdp::parse(text).unwrap();
        assert_eq!(sdp.direction(), Direction::Inactive);
        assert_eq!(sdp.audio().unwrap().port, 1234);
    }

    #[test]
    fn builds_and_negotiates_preferred_codecs() {
        let local = RtpEndpoint {
            ip: Ipv4Addr::new(10, 0, 0, 2).into(),
            port: 5000,
        };
        let codecs = CodecPreference::PcmuOnly.offered();
        let offer = build_offer_with_codecs(local, 9, Direction::SendRecv, codecs);
        let parsed = Sdp::parse(&offer).unwrap();
        assert_eq!(parsed.audio().unwrap().formats, vec!["0", "101"]);

        let both = Sdp::parse(OFFER).unwrap();
        let pcmu = CodecPreference::PcmuOnly;
        let pcma = CodecPreference::PcmaOnly;
        let picked = both.negotiate_with(None, pcmu).unwrap();
        assert_eq!(picked.codec, Codec::Pcmu);
        assert!(both.negotiate_with(None, pcma).is_some());
    }
}
