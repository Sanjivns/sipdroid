//! RTP version 2 packet handling and endpoint type.

use std::fmt;
use std::net::IpAddr;

pub const RTP_VERSION: u8 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct RtpEndpoint {
    pub ip: IpAddr,
    pub port: u16,
}

impl fmt::Display for RtpEndpoint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}:{}", self.ip, self.port)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RtpPacket {
    pub marker: bool,
    pub payload_type: u8,
    pub sequence: u16,
    pub timestamp: u32,
    pub ssrc: u32,
    pub payload: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RtpError(pub &'static str);

impl fmt::Display for RtpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for RtpError {}

impl RtpPacket {
    pub fn parse(data: &[u8]) -> Result<Self, RtpError> {
        if data.len() < 12 {
            return Err(RtpError("packet shorter than RTP header"));
        }
        if data[0] >> 6 != RTP_VERSION {
            return Err(RtpError("unsupported RTP version"));
        }
        let padding = data[0] & 0x20 != 0;
        let extension = data[0] & 0x10 != 0;
        let csrc_count = (data[0] & 0x0F) as usize;
        let mut header_len = 12 + csrc_count * 4;
        if data.len() < header_len {
            return Err(RtpError("truncated CSRC list"));
        }
        if extension {
            if data.len() < header_len + 4 {
                return Err(RtpError("truncated RTP extension header"));
            }
            let words = u16::from_be_bytes([data[header_len + 2], data[header_len + 3]]) as usize;
            header_len += 4 + words * 4;
            if data.len() < header_len {
                return Err(RtpError("truncated RTP extension payload"));
            }
        }
        let mut payload_end = data.len();
        if padding {
            let pad = *data.last().ok_or(RtpError("empty packet"))? as usize;
            if pad == 0 || pad > data.len().saturating_sub(header_len) {
                return Err(RtpError("invalid RTP padding"));
            }
            payload_end -= pad;
        }
        if payload_end < header_len {
            return Err(RtpError("RTP payload underflow"));
        }
        Ok(Self {
            marker: data[1] & 0x80 != 0,
            payload_type: data[1] & 0x7F,
            sequence: u16::from_be_bytes([data[2], data[3]]),
            timestamp: u32::from_be_bytes([data[4], data[5], data[6], data[7]]),
            ssrc: u32::from_be_bytes([data[8], data[9], data[10], data[11]]),
            payload: data[header_len..payload_end].to_vec(),
        })
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(12 + self.payload.len());
        out.push(RTP_VERSION << 6);
        out.push((u8::from(self.marker) << 7) | (self.payload_type & 0x7F));
        out.extend_from_slice(&self.sequence.to_be_bytes());
        out.extend_from_slice(&self.timestamp.to_be_bytes());
        out.extend_from_slice(&self.ssrc.to_be_bytes());
        out.extend_from_slice(&self.payload);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet() -> RtpPacket {
        RtpPacket {
            marker: true,
            payload_type: 8,
            sequence: 65535,
            timestamp: 0xDEAD_BEEF,
            ssrc: 0x1122_3344,
            payload: vec![0x55; 160],
        }
    }

    #[test]
    fn round_trips_packet_and_wraps_sequence() {
        let packet = packet();
        let parsed = RtpPacket::parse(&packet.to_bytes()).unwrap();
        assert_eq!(parsed, packet);
        assert_eq!(parsed.sequence.wrapping_add(1), 0);
    }

    #[test]
    fn skips_csrc_extension_and_padding() {
        let mut bytes = Vec::new();
        bytes.push(0x80 | 0x20 | 0x10 | 0x01); // v2, padding, extension, 1 CSRC
        bytes.push(8);
        bytes.extend_from_slice(&1u16.to_be_bytes());
        bytes.extend_from_slice(&2u32.to_be_bytes());
        bytes.extend_from_slice(&3u32.to_be_bytes());
        bytes.extend_from_slice(&10u32.to_be_bytes());
        bytes.extend_from_slice(&0u16.to_be_bytes()); // extension profile
        bytes.extend_from_slice(&2u16.to_be_bytes()); // two 32-bit words
        bytes.extend_from_slice(&[0, 1, 2, 3, 4, 5, 6, 7]);
        bytes.extend_from_slice(&[1, 2, 3, 4, 5]);
        bytes.extend_from_slice(&[0, 2]); // two bytes of padding
        let parsed = RtpPacket::parse(&bytes).unwrap();
        assert_eq!(parsed.sequence, 1);
        assert_eq!(parsed.timestamp, 2);
        assert_eq!(parsed.ssrc, 3);
        assert_eq!(parsed.payload, vec![1, 2, 3, 4, 5]);
    }

    #[test]
    fn rejects_bad_packets() {
        assert!(RtpPacket::parse(&[0x80; 11]).is_err());
        assert!(RtpPacket::parse(&[0x40; 12]).is_err());
        let mut bad_padding = packet().to_bytes();
        bad_padding[0] |= 0x20;
        *bad_padding.last_mut().unwrap() = 255;
        assert!(RtpPacket::parse(&bad_padding).is_err());
    }
}
