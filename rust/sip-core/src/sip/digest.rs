//! RFC 2617 / RFC 3261 MD5 Digest authentication.
//!
//! Only `qop="auth"` (and legacy no-qop) is implemented, which is what SIP
//! carriers use. `auth-int` is rejected rather than producing a bad response.

use md5::compute;
use rand::Rng;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Challenge {
    pub realm: String,
    pub nonce: String,
    pub qop: Vec<String>,
    pub opaque: Option<String>,
    pub algorithm: String,
    pub stale: bool,
}

#[derive(Debug, Clone, Default)]
pub struct DigestAuth {
    nonce: Option<String>,
    nonce_count: u32,
}

impl Challenge {
    pub fn parse(header: &str) -> Option<Self> {
        let header = header.trim();
        let rest = strip_scheme(header, "digest")?;
        // Some proxies coalesce several challenges. Keep only the first.
        let rest = match find_case_insensitive(rest, "digest ") {
            Some(index) if index > 0 => &rest[..index],
            _ => rest,
        };
        let params = parse_auth_params(rest);
        let realm = find(&params, "realm")?.to_string();
        let nonce = find(&params, "nonce")?.to_string();
        let qop = find(&params, "qop")
            .map(|value| {
                value
                    .split(',')
                    .map(|item| item.trim().to_ascii_lowercase())
                    .filter(|item| !item.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        let algorithm = find(&params, "algorithm")
            .map(|value| value.trim().to_ascii_uppercase())
            .unwrap_or_else(|| "MD5".to_string());
        Some(Self {
            realm,
            nonce,
            qop,
            opaque: find(&params, "opaque").map(str::to_string),
            algorithm,
            stale: find(&params, "stale")
                .map(|value| value.eq_ignore_ascii_case("true"))
                .unwrap_or(false),
        })
    }

    fn supports(&self) -> bool {
        if self.algorithm != "MD5" && self.algorithm != "MD5-SESS" {
            return false;
        }
        self.qop.is_empty() || self.qop.iter().any(|qop| qop == "auth")
    }
}

impl DigestAuth {
    pub fn response(
        &mut self,
        challenge: &Challenge,
        method: &str,
        uri: &str,
        username: &str,
        password: &str,
    ) -> Option<String> {
        if !challenge.supports() {
            return None;
        }
        if self.nonce.as_deref() != Some(challenge.nonce.as_str()) {
            self.nonce = Some(challenge.nonce.clone());
            self.nonce_count = 0;
        }
        self.nonce_count = self.nonce_count.saturating_add(1);
        let cnonce = random_hex();
        let nc = format!("{:08x}", self.nonce_count);
        let qop = challenge
            .qop
            .iter()
            .any(|qop| qop == "auth")
            .then_some("auth");
        let response = digest_response(
            challenge, method, uri, username, password, qop, &nc, &cnonce,
        )?;
        Some(format_authorization(
            challenge, username, uri, &response, qop, &nc, &cnonce,
        ))
    }
}

/// Exposed for deterministic tests and for callers that manage nonce counts.
#[allow(clippy::too_many_arguments)]
pub fn digest_response(
    challenge: &Challenge,
    method: &str,
    uri: &str,
    username: &str,
    password: &str,
    qop: Option<&str>,
    nc: &str,
    cnonce: &str,
) -> Option<String> {
    if !challenge.supports() {
        return None;
    }
    let mut ha1 = md5_hex(&format!("{username}:{}:{password}", challenge.realm));
    if challenge.algorithm == "MD5-SESS" {
        ha1 = md5_hex(&format!("{ha1}:{}:{cnonce}", challenge.nonce));
    }
    let ha2 = md5_hex(&format!("{method}:{uri}"));
    let response = match qop {
        Some("auth") => md5_hex(&format!(
            "{ha1}:{}:{nc}:{cnonce}:auth:{ha2}",
            challenge.nonce
        )),
        Some(_) => return None,
        None => md5_hex(&format!("{ha1}:{}:{ha2}", challenge.nonce)),
    };
    Some(response)
}

fn format_authorization(
    challenge: &Challenge,
    username: &str,
    uri: &str,
    response: &str,
    qop: Option<&str>,
    nc: &str,
    cnonce: &str,
) -> String {
    let mut value = format!(
        "Digest username=\"{}\", realm=\"{}\", nonce=\"{}\", uri=\"{}\", response=\"{}\", algorithm={}",
        quote(username),
        quote(&challenge.realm),
        quote(&challenge.nonce),
        quote(uri),
        response,
        challenge.algorithm
    );
    if let Some(qop) = qop {
        value.push_str(&format!(
            ", qop={qop}, nc={nc}, cnonce=\"{}\"",
            quote(cnonce)
        ));
    }
    if let Some(opaque) = &challenge.opaque {
        value.push_str(&format!(", opaque=\"{}\"", quote(opaque)));
    }
    value
}

fn md5_hex(value: &str) -> String {
    format!("{:x}", compute(value.as_bytes()))
}

fn quote(value: &str) -> String {
    value.replace('\\', "\\\\").replace('"', "\\\"")
}

fn random_hex() -> String {
    format!("{:016x}", rand::thread_rng().gen::<u64>())
}

fn strip_scheme<'a>(value: &'a str, scheme: &str) -> Option<&'a str> {
    if value.len() < scheme.len() || !value[..scheme.len()].eq_ignore_ascii_case(scheme) {
        return None;
    }
    let rest = &value[scheme.len()..];
    if !rest.starts_with(' ') {
        return None;
    }
    Some(rest.trim_start())
}

fn find_case_insensitive(haystack: &str, needle: &str) -> Option<usize> {
    let lower = haystack.to_ascii_lowercase();
    lower.find(needle)
}

fn parse_auth_params(input: &str) -> Vec<(String, String)> {
    split_outside_quotes(input, ',')
        .into_iter()
        .filter_map(|part| {
            let (key, value) = part.split_once('=')?;
            let key = key.trim().to_ascii_lowercase();
            if key.is_empty() {
                return None;
            }
            Some((key, unquote(value.trim())))
        })
        .collect()
}

fn find<'a>(params: &'a [(String, String)], name: &str) -> Option<&'a str> {
    params
        .iter()
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .map(|(_, value)| value.as_str())
}

fn unquote(value: &str) -> String {
    let value = value.trim();
    if !(value.starts_with('"') && value.ends_with('"') && value.len() >= 2) {
        return value.to_string();
    }
    let inner = &value[1..value.len() - 1];
    let mut output = String::with_capacity(inner.len());
    let mut escaped = false;
    for ch in inner.chars() {
        if escaped {
            output.push(ch);
            escaped = false;
        } else if ch == '\\' {
            escaped = true;
        } else {
            output.push(ch);
        }
    }
    output
}

fn split_outside_quotes(input: &str, separator: char) -> Vec<&str> {
    let mut parts = Vec::new();
    let mut start = 0;
    let mut quoted = false;
    let mut escaped = false;
    for (index, ch) in input.char_indices() {
        if escaped {
            escaped = false;
            continue;
        }
        match ch {
            '\\' if quoted => escaped = true,
            '"' => quoted = !quoted,
            ch if ch == separator && !quoted => {
                parts.push(&input[start..index]);
                start = index + ch.len_utf8();
            }
            _ => {}
        }
    }
    parts.push(&input[start..]);
    parts
}

#[cfg(test)]
mod tests {
    use super::*;

    fn challenge() -> Challenge {
        Challenge {
            realm: "testrealm@host.com".into(),
            nonce: "dcd98b7102dd2f0e8b11d0f600bfb0c093".into(),
            qop: vec!["auth".into()],
            opaque: Some("5ccc069c403ebaf9f0171e9517f40e41".into()),
            algorithm: "MD5".into(),
            stale: false,
        }
    }

    #[test]
    fn matches_rfc_2617_example() {
        let response = digest_response(
            &challenge(),
            "GET",
            "/dir/index.html",
            "Mufasa",
            "Circle Of Life",
            Some("auth"),
            "00000001",
            "0a4f113b",
        )
        .unwrap();
        assert_eq!(response, "6629fae49393a05397450978507c4ef1");
    }

    #[test]
    fn parses_quoted_challenge_and_stale() {
        let parsed = Challenge::parse(
            "Digest realm=\"example.com\", nonce=\"abc,123\", qop=\"auth,auth-int\", opaque=\"o=\\\"1\\\"\", algorithm=MD5, stale=true",
        )
        .unwrap();
        assert_eq!(parsed.realm, "example.com");
        assert_eq!(parsed.nonce, "abc,123");
        assert_eq!(parsed.qop, vec!["auth", "auth-int"]);
        assert_eq!(parsed.opaque.as_deref(), Some("o=\"1\""));
        assert!(parsed.stale);
        assert!(parsed.supports());
    }

    #[test]
    fn legacy_no_qop_and_md5_sess() {
        let mut legacy = challenge();
        legacy.qop.clear();
        let response = digest_response(
            &legacy,
            "REGISTER",
            "sip:example.com",
            "alice",
            "secret",
            None,
            "00000000",
            "",
        )
        .unwrap();
        assert_eq!(response.len(), 32);

        let mut sess = challenge();
        sess.algorithm = "MD5-SESS".into();
        let response = digest_response(
            &sess,
            "GET",
            "/x",
            "Mufasa",
            "Circle Of Life",
            Some("auth"),
            "00000001",
            "0a4f113b",
        )
        .unwrap();
        assert_eq!(response.len(), 32);
    }

    #[test]
    fn rejects_unsupported_qop() {
        let mut challenge = challenge();
        challenge.qop = vec!["auth-int".into()];
        assert!(digest_response(
            &challenge,
            "INVITE",
            "sip:b@c",
            "a",
            "b",
            Some("auth"),
            "00000001",
            "x",
        )
        .is_none());
    }

    #[test]
    fn authorization_header_contains_required_fields_and_counts() {
        let challenge = Challenge::parse(
            "Digest realm=\"r\", nonce=\"n\", qop=\"auth\", opaque=\"o\", algorithm=MD5",
        )
        .unwrap();
        let mut auth = DigestAuth::default();
        let first = auth
            .response(&challenge, "REGISTER", "sip:r", "u", "p")
            .unwrap();
        assert!(first.contains("username=\"u\""));
        assert!(first.contains("nc=00000001"));
        assert!(first.contains("opaque=\"o\""));
        assert!(first.contains("qop=auth"));
        let second = auth
            .response(&challenge, "REGISTER", "sip:r", "u", "p")
            .unwrap();
        assert!(second.contains("nc=00000002"));
    }
}
