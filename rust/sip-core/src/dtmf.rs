//! RFC 2833 / RFC 4733 telephone-event packets.

use crate::rtp::RtpPacket;

/// The payload type Sipdroid offers. Carriers may answer with a different
/// dynamic type; callers pass the negotiated type into `packets`.
pub const TELEPHONE_EVENT_PAYLOAD_TYPE: u8 = 101;
pub const SAMPLE_RATE: u32 = 8_000;
const TONE_PACKET_MS: u32 = 20;
const END_PACKET_COUNT: usize = 3;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DtmfEvent {
    pub code: u8,
    pub end: bool,
    pub volume: u8,
    pub duration: u16,
}

impl DtmfEvent {
    pub fn parse(payload: &[u8]) -> Option<Self> {
        if payload.len() < 4 {
            return None;
        }
        let duration = u16::from_be_bytes([payload[2], payload[3]]);
        Some(Self {
            code: payload[0],
            end: payload[1] & 0x80 != 0,
            volume: payload[1] & 0x3F,
            duration,
        })
    }

    pub fn payload(&self) -> [u8; 4] {
        let second = (u8::from(self.end) << 7) | (self.volume & 0x3F);
        let [hi, lo] = self.duration.to_be_bytes();
        [self.code, second, hi, lo]
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DtmfTone {
    pub code: u8,
    pub volume: u8,
    pub duration_ms: u16,
}

impl DtmfTone {
    pub fn digit(digit: char) -> Option<Self> {
        Self::new(digit, 160)
    }

    pub fn new(digit: char, duration_ms: u16) -> Option<Self> {
        let code = match digit {
            '0'..='9' => digit as u8 - b'0',
            '*' => 10,
            '#' => 11,
            'A' | 'a' => 12,
            'B' | 'b' => 13,
            'C' | 'c' => 14,
            'D' | 'd' => 15,
            _ => return None,
        };
        Some(Self {
            code,
            volume: 10,
            duration_ms: duration_ms.max(TONE_PACKET_MS as u16),
        })
    }

    /// Builds the event packets: a short burst followed by exactly three
    /// end packets. All packets of one event share the RTP timestamp.
    pub fn packets(
        &self,
        sequence: u16,
        timestamp: u32,
        ssrc: u32,
        payload_type: u8,
    ) -> Vec<RtpPacket> {
        let intervals = (u32::from(self.duration_ms) / TONE_PACKET_MS).max(1);
        let tone_duration =
            (intervals * (SAMPLE_RATE / 1000) * TONE_PACKET_MS).min(u32::from(u16::MAX)) as u16;
        let mut packets = Vec::with_capacity(intervals as usize + END_PACKET_COUNT);
        let mut sequence = sequence;

        for index in 0..intervals {
            let duration = ((index + 1) * TONE_PACKET_MS * (SAMPLE_RATE / 1000))
                .min(u32::from(u16::MAX)) as u16;
            packets.push(RtpPacket {
                marker: index == 0,
                payload_type,
                sequence,
                timestamp,
                ssrc,
                payload: DtmfEvent {
                    code: self.code,
                    end: false,
                    volume: self.volume,
                    duration,
                }
                .payload()
                .to_vec(),
            });
            sequence = sequence.wrapping_add(1);
        }
        for _ in 0..END_PACKET_COUNT {
            packets.push(RtpPacket {
                marker: false,
                payload_type,
                sequence,
                timestamp,
                ssrc,
                payload: DtmfEvent {
                    code: self.code,
                    end: true,
                    volume: self.volume,
                    duration: tone_duration,
                }
                .payload()
                .to_vec(),
            });
            sequence = sequence.wrapping_add(1);
        }
        packets
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn digit_mapping_and_invalid_digits() {
        assert_eq!(DtmfTone::new('5', 160).unwrap().code, 5);
        assert_eq!(DtmfTone::new('*', 160).unwrap().code, 10);
        assert_eq!(DtmfTone::new('#', 160).unwrap().code, 11);
        assert_eq!(DtmfTone::new('d', 160).unwrap().code, 15);
        assert!(DtmfTone::new('x', 160).is_none());
    }

    #[test]
    fn emits_three_end_packets_with_shared_timestamp() {
        let packets = DtmfTone::new('5', 60).unwrap().packets(
            65534,
            1234,
            0xAABB_CCDD,
            TELEPHONE_EVENT_PAYLOAD_TYPE,
        );
        assert_eq!(packets.len(), 6);
        assert_eq!(packets[0].sequence, 65534);
        assert_eq!(packets[1].sequence, 65535);
        assert_eq!(packets[2].sequence, 0);
        assert!(packets.iter().all(|packet| packet.timestamp == 1234));
        assert!(packets[0].marker);
        assert!(packets[1..].iter().all(|packet| !packet.marker));

        let events: Vec<_> = packets
            .iter()
            .map(|packet| DtmfEvent::parse(&packet.payload).unwrap())
            .collect();
        assert_eq!(events.iter().filter(|event| event.end).count(), 3);
        assert_eq!(events[0].duration, 160);
        assert_eq!(events[2].duration, 480);
        assert_eq!(events[3].duration, 480);
        assert!(events[..3].iter().all(|event| !event.end));
        assert!(events[3..].iter().all(|event| event.end));
    }

    #[test]
    fn parses_payload_fields() {
        let event = DtmfEvent {
            code: 12,
            end: true,
            volume: 7,
            duration: 320,
        };
        assert_eq!(DtmfEvent::parse(&event.payload()), Some(event));
        assert!(DtmfEvent::parse(&[1, 2, 3]).is_none());
    }
}
