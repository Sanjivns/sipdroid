//! ITU-T G.711 A-law and µ-law, 8 kHz, mono.
//!
//! These are direct integer implementations of the standard companding curves.
//! They allocate nothing and are safe to call from the RTP/audio tasks.

const ALAW_SEG_END: [i32; 8] = [0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF];
const ULAW_SEG_END: [i32; 8] = [0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF];
const ULAW_BIAS_SHIFTED: i32 = 0x21; // 0x84 >> 2
const ULAW_CLIP_SHIFTED: i32 = 8159; // 32635 >> 2

pub fn alaw_encode_sample(sample: i16) -> u8 {
    let mut pcm = (sample as i32) >> 3;
    let mask = if pcm >= 0 {
        0xD5
    } else {
        pcm = -pcm - 1;
        0x55
    };
    let segment = search(pcm, &ALAW_SEG_END) as i32;
    if segment >= 8 {
        return (0x7F ^ mask) as u8;
    }
    let mut value = segment << 4;
    if segment < 2 {
        value |= (pcm >> 1) & 0x0F;
    } else {
        value |= (pcm >> segment) & 0x0F;
    }
    (value ^ mask) as u8
}

pub fn alaw_decode_sample(byte: u8) -> i16 {
    let value = byte ^ 0x55;
    let mut decoded = ((value & 0x0F) as i32) << 4;
    let segment = ((value & 0x70) >> 4) as i32;
    match segment {
        0 => decoded += 8,
        1 => decoded += 0x108,
        _ => {
            decoded += 0x108;
            decoded <<= segment - 1;
        }
    }
    if value & 0x80 != 0 {
        decoded as i16
    } else {
        (-decoded) as i16
    }
}

pub fn ulaw_encode_sample(sample: i16) -> u8 {
    let mut pcm = (sample as i32) >> 2;
    let mask = if pcm < 0 {
        pcm = -pcm;
        0x7F
    } else {
        0xFF
    };
    if pcm > ULAW_CLIP_SHIFTED {
        pcm = ULAW_CLIP_SHIFTED;
    }
    pcm += ULAW_BIAS_SHIFTED;
    let segment = search(pcm, &ULAW_SEG_END) as i32;
    if segment >= 8 {
        return (0x7F ^ mask) as u8;
    }
    let value = (segment << 4) | ((pcm >> (segment + 1)) & 0x0F);
    (value ^ mask) as u8
}

pub fn ulaw_decode_sample(byte: u8) -> i16 {
    let value = !byte;
    let mut decoded = ((((value & 0x0F) as i32) << 3) + 0x84) << ((value & 0x70) >> 4);
    if value & 0x80 != 0 {
        decoded = 0x84 - decoded;
    } else {
        decoded -= 0x84;
    }
    decoded.clamp(i16::MIN as i32, i16::MAX as i32) as i16
}

fn search(value: i32, table: &[i32]) -> usize {
    for (index, limit) in table.iter().enumerate() {
        if value <= *limit {
            return index;
        }
    }
    table.len()
}

#[cfg(test)]
mod tests {
    use super::*;

    // Vectors generated with Python's audioop for the same PCM16 samples.
    #[test]
    fn alaw_matches_reference_vectors() {
        let samples = [-32768i16, -16384, -1000, -1, 0, 1, 1000, 16384, 32767];
        let encoded = [42u8, 58, 122, 85, 213, 213, 250, 165, 170];
        let decoded = [-32256i16, -16128, -1008, -8, 8, 8, 1008, 16896, 32256];
        for ((sample, expected), decoded) in samples.iter().zip(encoded).zip(decoded) {
            let code = alaw_encode_sample(*sample);
            assert_eq!(code, expected, "encode {sample}");
            assert_eq!(alaw_decode_sample(code), decoded, "decode {code}");
        }
    }

    #[test]
    fn ulaw_matches_reference_vectors() {
        let samples = [-32768i16, -16384, -1000, -1, 0, 1, 1000, 16384, 32767];
        let encoded = [0u8, 15, 78, 126, 255, 255, 206, 143, 128];
        let decoded = [-32124i16, -16764, -988, -8, 0, 0, 988, 16764, 32124];
        for ((sample, expected), decoded) in samples.iter().zip(encoded).zip(decoded) {
            let code = ulaw_encode_sample(*sample);
            assert_eq!(code, expected, "encode {sample}");
            assert_eq!(ulaw_decode_sample(code), decoded, "decode {code}");
        }
    }

    #[test]
    fn every_code_decodes_and_reencodes_identically() {
        for code in 0..=255u8 {
            let pcm = alaw_decode_sample(code);
            assert_eq!(alaw_encode_sample(pcm), code, "A-law {code}");
            // 0x7F is the µ-law negative-zero code. It decodes like 0xFF and
            // legitimately re-encodes as the canonical 0xFF.
            if code != 0x7F {
                let pcm = ulaw_decode_sample(code);
                assert_eq!(ulaw_encode_sample(pcm), code, "µ-law {code}");
            }
        }
    }
}
