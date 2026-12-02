//! The two mandatory narrow-band codecs and PCM16 frame conversion.

use crate::g711;

pub const CLOCK_RATE: u32 = 8_000;
pub const FRAME_MS: u32 = 20;
pub const FRAME_SAMPLES: usize = 160;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Codec {
    Pcma,
    Pcmu,
}

impl Codec {
    /// Payload type used by RFC 3551 for the static G.711 codecs.
    pub fn payload_type(self) -> u8 {
        match self {
            Codec::Pcma => 8,
            Codec::Pcmu => 0,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Codec::Pcma => "PCMA",
            Codec::Pcmu => "PCMU",
        }
    }

    pub fn from_payload_type(payload_type: u8) -> Option<Self> {
        match payload_type {
            8 => Some(Codec::Pcma),
            0 => Some(Codec::Pcmu),
            _ => None,
        }
    }

    pub fn from_name(name: &str) -> Option<Self> {
        match name.to_ascii_uppercase().as_str() {
            "PCMA" | "G711A" | "ALAW" => Some(Codec::Pcma),
            "PCMU" | "G711U" | "ULAW" => Some(Codec::Pcmu),
            _ => None,
        }
    }

    pub fn clock_rate(self) -> u32 {
        CLOCK_RATE
    }

    pub fn frame_samples(self) -> usize {
        FRAME_SAMPLES
    }

    /// Encodes up to `min(pcm.len(), out.len(), ENCODED_FRAME_SAMPLES)` bytes.
    pub fn encode(self, pcm: &[i16], out: &mut [u8]) -> usize {
        let count = pcm.len().min(out.len());
        match self {
            Codec::Pcma => {
                for (sample, byte) in pcm.iter().zip(out.iter_mut()).take(count) {
                    *byte = g711::alaw_encode_sample(*sample);
                }
            }
            Codec::Pcmu => {
                for (sample, byte) in pcm.iter().zip(out.iter_mut()).take(count) {
                    *byte = g711::ulaw_encode_sample(*sample);
                }
            }
        }
        count
    }

    /// Decodes up to `min(encoded.len(), out.len())` samples.
    pub fn decode(self, encoded: &[u8], out: &mut [i16]) -> usize {
        let count = encoded.len().min(out.len());
        match self {
            Codec::Pcma => {
                for (byte, sample) in encoded.iter().zip(out.iter_mut()).take(count) {
                    *sample = g711::alaw_decode_sample(*byte);
                }
            }
            Codec::Pcmu => {
                for (byte, sample) in encoded.iter().zip(out.iter_mut()).take(count) {
                    *sample = g711::ulaw_decode_sample(*byte);
                }
            }
        }
        count
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CodecPreference {
    #[default]
    Auto,
    PcmaOnly,
    PcmuOnly,
    PcmuFirst,
}

impl CodecPreference {
    pub fn parse(value: &str) -> Self {
        match value.trim().to_ascii_lowercase().as_str() {
            "pcma" | "pcma_only" => Self::PcmaOnly,
            "pcmu" | "pcmu_only" => Self::PcmuOnly,
            "pcmu_first" => Self::PcmuFirst,
            _ => Self::Auto,
        }
    }

    pub fn offered(self) -> &'static [Codec] {
        match self {
            Self::Auto => &[Codec::Pcma, Codec::Pcmu],
            Self::PcmuFirst => &[Codec::Pcmu, Codec::Pcma],
            Self::PcmaOnly => &[Codec::Pcma],
            Self::PcmuOnly => &[Codec::Pcmu],
        }
    }

    pub fn allows(self, codec: Codec) -> bool {
        self.offered().contains(&codec)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_exactly_one_20ms_frame() {
        let mut pcm = [0i16; FRAME_SAMPLES];
        for (index, sample) in pcm.iter_mut().enumerate() {
            *sample = ((index as i32 * 200) - 16000) as i16;
        }
        let mut encoded = [0u8; FRAME_SAMPLES];
        let mut decoded = [0i16; FRAME_SAMPLES];
        for codec in [Codec::Pcma, Codec::Pcmu] {
            assert_eq!(codec.encode(&pcm, &mut encoded), 160);
            assert_eq!(codec.decode(&encoded, &mut decoded), 160);
            let error: i64 = pcm
                .iter()
                .zip(decoded.iter())
                .map(|(a, b)| (i64::from(*a) - i64::from(*b)).abs())
                .sum();
            // G.711 is lossy; this loose check catches wrong tables/shifts.
            assert!(error < 40_000, "{codec:?} error {error}");
        }
    }

    #[test]
    fn known_payload_types() {
        assert_eq!(Codec::Pcma.payload_type(), 8);
        assert_eq!(Codec::Pcmu.payload_type(), 0);
        assert_eq!(Codec::from_name("pcmu"), Some(Codec::Pcmu));
        assert_eq!(Codec::from_payload_type(8), Some(Codec::Pcma));
        assert_eq!(Codec::from_payload_type(101), None);
    }

    #[test]
    fn codec_preference_filters_and_orders() {
        let pcma = CodecPreference::PcmaOnly;
        let pcmu = CodecPreference::PcmuOnly;
        let pcmu_first = CodecPreference::PcmuFirst;
        let auto = CodecPreference::Auto;
        assert_eq!(CodecPreference::parse("pcma_only"), pcma);
        assert_eq!(CodecPreference::parse("pcmu"), pcmu);
        assert_eq!(CodecPreference::parse("pcmu_first"), pcmu_first);
        assert_eq!(CodecPreference::parse("unknown"), auto);
        assert_eq!(auto.offered(), &[Codec::Pcma, Codec::Pcmu]);
        assert_eq!(pcmu_first.offered(), &[Codec::Pcmu, Codec::Pcma]);
        assert!(pcma.allows(Codec::Pcma));
        assert!(!pcma.allows(Codec::Pcmu));
    }
}
