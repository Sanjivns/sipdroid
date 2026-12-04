//! Minimal RFC 5389 STUN Binding client.
//!
//! Only what is needed to learn the NAT-mapped address of the SIP socket: one
//! unauthenticated Binding Request and the parsing of its response. No
//! framing, retransmission or credential support is provided.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use rand::Rng;

pub const MAGIC_COOKIE: u32 = 0x2112_A442;
const BINDING_REQUEST: u16 = 0x0001;
const BINDING_RESPONSE: u16 = 0x0101;
const ATTR_MAPPED_ADDRESS: u16 = 0x0001;
const ATTR_XOR_MAPPED_ADDRESS: u16 = 0x0020;
/// Fixed STUN header: type, length, magic cookie and 12-byte transaction ID.
pub const HEADER_LEN: usize = 20;
const TRANSACTION_LEN: usize = 12;

/// Builds a Binding Request and returns it with the transaction ID to match.
pub fn binding_request() -> ([u8; HEADER_LEN], [u8; TRANSACTION_LEN]) {
    let mut transaction = [0u8; TRANSACTION_LEN];
    rand::thread_rng().fill(&mut transaction);
    (encode_request(&transaction), transaction)
}

fn encode_request(transaction: &[u8; TRANSACTION_LEN]) -> [u8; HEADER_LEN] {
    let mut buffer = [0u8; HEADER_LEN];
    buffer[0..2].copy_from_slice(&BINDING_REQUEST.to_be_bytes());
    // A Binding Request carries no attributes, so the length stays zero.
    buffer[2..4].copy_from_slice(&0u16.to_be_bytes());
    buffer[4..8].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
    buffer[8..HEADER_LEN].copy_from_slice(transaction);
    buffer
}

/// Parses a Binding Response and returns the mapped address, if present.
///
/// Prefers `XOR-MAPPED-ADDRESS`, falls back to `MAPPED-ADDRESS`, and rejects a
/// response whose transaction ID does not match the request.
pub fn parse_response(data: &[u8], transaction: &[u8; TRANSACTION_LEN]) -> Option<SocketAddr> {
    if data.len() < HEADER_LEN {
        return None;
    }
    if u16::from_be_bytes([data[0], data[1]]) != BINDING_RESPONSE {
        return None;
    }
    if u32::from_be_bytes([data[4], data[5], data[6], data[7]]) != MAGIC_COOKIE {
        return None;
    }
    if &data[8..HEADER_LEN] != transaction.as_slice() {
        return None;
    }
    let length = u16::from_be_bytes([data[2], data[3]]) as usize;
    let end = HEADER_LEN.saturating_add(length).min(data.len());
    let mut fallback = None;
    let mut offset = HEADER_LEN;
    while offset + 4 <= end {
        let kind = u16::from_be_bytes([data[offset], data[offset + 1]]);
        let attr_len = u16::from_be_bytes([data[offset + 2], data[offset + 3]]) as usize;
        let value_start = offset + 4;
        let Some(value_end) = value_start.checked_add(attr_len) else {
            break;
        };
        if value_end > end {
            break;
        }
        let value = &data[value_start..value_end];
        match kind {
            ATTR_XOR_MAPPED_ADDRESS => {
                if let Some(addr) = decode_address(value, true, transaction) {
                    return Some(addr);
                }
            }
            ATTR_MAPPED_ADDRESS => {
                fallback = fallback.or_else(|| decode_address(value, false, transaction));
            }
            _ => {}
        }
        // Attributes are padded to the next 4-byte boundary.
        offset = value_start + ((attr_len + 3) & !3);
    }
    fallback
}

fn decode_address(
    value: &[u8],
    xor: bool,
    transaction: &[u8; TRANSACTION_LEN],
) -> Option<SocketAddr> {
    if value.len() < 4 {
        return None;
    }
    let family = value[1];
    let raw_port = u16::from_be_bytes([value[2], value[3]]);
    let port = if xor {
        raw_port ^ (MAGIC_COOKIE >> 16) as u16
    } else {
        raw_port
    };
    match family {
        0x01 => {
            if value.len() < 8 {
                return None;
            }
            let raw = u32::from_be_bytes([value[4], value[5], value[6], value[7]]);
            let ip = if xor { raw ^ MAGIC_COOKIE } else { raw };
            Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(ip)), port))
        }
        0x02 => {
            if value.len() < 20 {
                return None;
            }
            let mut octets = [0u8; 16];
            octets.copy_from_slice(&value[4..20]);
            if xor {
                let mut key = [0u8; 16];
                key[..4].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
                key[4..].copy_from_slice(transaction);
                for (byte, mask) in octets.iter_mut().zip(key) {
                    *byte ^= mask;
                }
            }
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(octets)), port))
        }
        _ => None,
    }
}

/// Returns the shared mapping when every responding STUN server saw the same
/// cone mapping, or `None` for symmetric NAT.
///
/// Two identical observations from different destinations prove cone NAT even
/// when the external port differs from the local port. A single observation is
/// only trusted when the port is preserved.
pub fn cone_mapping(local: SocketAddr, mapped: &[Option<SocketAddr>]) -> Option<SocketAddr> {
    let first = mapped.first().copied().flatten();
    let second = mapped.get(1).copied().flatten();
    match (first, second) {
        (Some(a), Some(b)) => (a == b).then_some(a),
        (Some(a), None) | (None, Some(a)) => (a.port() == local.port()).then_some(a),
        (None, None) => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // RFC 5769 test vectors (sample request, IPv4 and IPv6 responses).
    const TRANSACTION: [u8; 12] = [
        0xb7, 0xe7, 0xa7, 0x01, 0xbc, 0x34, 0xd6, 0x86, 0xfa, 0x87, 0xdf, 0xae,
    ];

    fn hex(bytes: &str) -> Vec<u8> {
        let clean: String = bytes.split_whitespace().collect();
        (0..clean.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&clean[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn encodes_a_binding_request() {
        let request = encode_request(&TRANSACTION);
        assert_eq!(request.len(), HEADER_LEN);
        assert_eq!(&request[0..2], &[0x00, 0x01]);
        assert_eq!(&request[2..4], &[0x00, 0x00]);
        assert_eq!(&request[4..8], &MAGIC_COOKIE.to_be_bytes());
        assert_eq!(&request[8..20], &TRANSACTION);
    }

    #[test]
    fn generated_requests_share_the_transaction_id() {
        let (request, transaction) = binding_request();
        assert_eq!(&request[8..20], &transaction);
        assert_eq!(&request[4..8], &MAGIC_COOKIE.to_be_bytes());
    }

    #[test]
    fn decodes_ipv4_xor_mapped_address() {
        let response = hex("0101003c2112a442b7e7a701bc34d686fa87dfae\
             8022000b7465737420766563746f7220\
             002000080001a147e112a643\
             000800140000044c6e6f20726573746f61726520756e69766572736974790000");
        let mapped = parse_response(&response, &TRANSACTION).expect("mapped address");
        assert_eq!(mapped, "192.0.2.1:32853".parse().unwrap());
    }

    #[test]
    fn decodes_ipv6_xor_mapped_address() {
        let response = hex("010100482112a442b7e7a701bc34d686fa87dfae\
             8022000b7465737420766563746f7220\
             002000140002a1470113a9faa5d3f179bc25f4b5bed2b9d9\
             000800140000044c6e6f20726573746f61726520756e69766572736974790000");
        let mapped = parse_response(&response, &TRANSACTION).expect("mapped address");
        assert_eq!(
            mapped,
            "[2001:db8:1234:5678:11:2233:4455:6677]:32853"
                .parse()
                .unwrap()
        );
    }

    #[test]
    fn decodes_mapped_address_fallback() {
        // MAPPED-ADDRESS 192.0.2.1:32853 with no XOR-MAPPED-ADDRESS present.
        let response = hex("0101000c2112a442b7e7a701bc34d686fa87dfae0001000800018055c0000201");
        let mapped = parse_response(&response, &TRANSACTION).expect("mapped address");
        assert_eq!(mapped, "192.0.2.1:32853".parse().unwrap());
    }

    #[test]
    fn rejects_a_wrong_transaction_id() {
        let response = hex("0101000c2112a442b7e7a701bc34d686fa87dfae0001000800018055c0000201");
        let mut wrong = TRANSACTION;
        wrong[0] ^= 0xff;
        assert!(parse_response(&response, &wrong).is_none());
        assert!(parse_response(&response, &TRANSACTION).is_some());
    }

    #[test]
    fn rejects_a_truncated_header() {
        assert!(parse_response(&[0u8; 12], &TRANSACTION).is_none());
    }

    #[test]
    fn accepts_port_preserving_cone_mappings() {
        let local: SocketAddr = "192.168.0.110:49409".parse().unwrap();
        let public: SocketAddr = "203.0.113.9:49409".parse().unwrap();
        assert_eq!(
            cone_mapping(local, &[Some(public), Some(public)]),
            Some(public)
        );
    }

    #[test]
    fn accepts_matching_cone_mappings_with_a_translated_port() {
        let local: SocketAddr = "192.168.0.110:49409".parse().unwrap();
        let public: SocketAddr = "103.132.181.205:28551".parse().unwrap();
        // Two independent servers agree: cone NAT, even though the external
        // port differs from the local one.
        assert_eq!(
            cone_mapping(local, &[Some(public), Some(public)]),
            Some(public)
        );
    }

    #[test]
    fn rejects_symmetric_or_port_translating_mappings() {
        let local: SocketAddr = "192.168.0.110:49409".parse().unwrap();
        let google: SocketAddr = "203.0.113.9:28551".parse().unwrap();
        let cloudflare: SocketAddr = "203.0.113.9:31117".parse().unwrap();
        assert_eq!(cone_mapping(local, &[Some(google), Some(cloudflare)]), None);
        // One response with a translated port is treated as symmetric too.
        assert_eq!(cone_mapping(local, &[Some(google), None]), None);
        assert_eq!(cone_mapping(local, &[None, None]), None);
    }
}
