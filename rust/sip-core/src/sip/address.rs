//! Small name-addr / URI helpers used by the signaling engine.
//!
//! This is deliberately not a complete RFC 3261 URI implementation. It parses
//! exactly what Sipdroid needs: display names, sip/sips URIs, header tags and
//! semicolon parameters. Anything containing CR/LF is rejected so user input
//! can never inject a SIP header.

use std::fmt;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Address {
    pub display_name: Option<String>,
    pub uri: String,
    pub params: Vec<(String, String)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AddressError(String);

impl fmt::Display for AddressError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for AddressError {}

impl Address {
    pub fn parse(value: &str) -> Result<Self, AddressError> {
        reject_controls(value)?;
        let value = value.trim();
        if value.is_empty() {
            return Err(AddressError("empty address".into()));
        }

        let (display_name, rest) = if value.starts_with('"') {
            let (quoted, rest) = take_quoted(value)?;
            let rest = rest.trim_start();
            (Some(quoted), rest)
        } else {
            (None, value)
        };

        if rest.is_empty() {
            return Err(AddressError("address has no URI".into()));
        }

        if let Some(lt) = rest.find('<') {
            let gt = rest[lt..]
                .find('>')
                .map(|index| index + lt)
                .ok_or_else(|| AddressError("unterminated URI".into()))?;
            let uri = rest[lt + 1..gt].trim();
            if uri.is_empty() {
                return Err(AddressError("empty URI".into()));
            }
            let before = rest[..lt].trim();
            let display_name = if let Some(name) = display_name {
                Some(name)
            } else if before.is_empty() {
                None
            } else {
                Some(unquote(before)?)
            };
            Ok(Self {
                display_name,
                uri: uri.to_string(),
                params: parse_params(rest[gt + 1..].trim_start()),
            })
        } else {
            let (uri, params) = split_uri_params(rest);
            if uri.is_empty() {
                return Err(AddressError("empty URI".into()));
            }
            Ok(Self {
                display_name,
                uri: uri.to_string(),
                params: parse_params(params),
            })
        }
    }

    pub fn param(&self, name: &str) -> Option<&str> {
        self.params
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn tag(&self) -> Option<&str> {
        self.param("tag")
    }

    pub fn user(&self) -> Option<&str> {
        sip_user(&self.uri)
    }
}

/// Adds a tag to a To/From header unless one is already present. Keeps the
/// original formatting of the header (quotes, URI parameters, whitespace).
pub fn with_tag(value: &str, tag: &str) -> String {
    if Address::parse(value)
        .ok()
        .and_then(|address| address.tag().map(str::to_string))
        .is_some()
    {
        return value.to_string();
    }
    let trimmed = value.trim_end();
    format!("{trimmed};tag={tag}")
}

/// Parameters following a Via sent-by, Contact URI, etc.
pub fn parse_params(input: &str) -> Vec<(String, String)> {
    let mut params = Vec::new();
    for part in split_outside_quotes(input, ';') {
        let part = part.trim();
        if part.is_empty() {
            continue;
        }
        let (key, value) = match part.split_once('=') {
            Some((key, value)) => (key.trim(), value.trim()),
            None => (part, ""),
        };
        if key.is_empty() {
            continue;
        }
        params.push((key.to_ascii_lowercase(), unquote(value).unwrap_or_default()));
    }
    params
}

pub fn param<'a>(params: &'a [(String, String)], name: &str) -> Option<&'a str> {
    params
        .iter()
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .map(|(_, value)| value.as_str())
}

/// Finds all ``;name=value`` parameters in a Via header.
pub fn via_params(value: &str) -> Vec<(String, String)> {
    match value.find(';') {
        Some(index) => parse_params(&value[index..]),
        None => Vec::new(),
    }
}

pub fn is_sip_uri(uri: &str) -> bool {
    let lower = uri.trim().to_ascii_lowercase();
    lower.starts_with("sip:") || lower.starts_with("sips:")
}

pub fn sip_user(uri: &str) -> Option<&str> {
    let rest = uri
        .trim()
        .strip_prefix("sip:")
        .or_else(|| uri.trim().strip_prefix("SIP:"))
        .or_else(|| uri.trim().strip_prefix("sips:"))
        .or_else(|| uri.trim().strip_prefix("SIPS:"))?;
    let authority = rest.split([';', '?']).next()?;
    let user = authority.split('@').next()?;
    if user.is_empty() || !authority.contains('@') {
        return None;
    }
    Some(user)
}

/// Extracts `host` and optional `port` from a sip/sips URI.
pub fn uri_host_port(uri: &str) -> Option<(String, Option<u16>)> {
    let trimmed = uri.trim();
    let rest = trimmed
        .strip_prefix("sip:")
        .or_else(|| trimmed.strip_prefix("SIP:"))
        .or_else(|| trimmed.strip_prefix("sips:"))
        .or_else(|| trimmed.strip_prefix("SIPS:"))?;
    let authority = rest.split([';', '?']).next()?;
    let host_port = match authority.rsplit_once('@') {
        Some((_, host_port)) => host_port,
        None => authority,
    };
    if host_port.is_empty() {
        return None;
    }
    if let Some(rest) = host_port.strip_prefix('[') {
        let (host, tail) = rest.split_once(']')?;
        let port = tail
            .strip_prefix(':')
            .and_then(|value| value.parse::<u16>().ok());
        return Some((host.to_string(), port));
    }
    match host_port.rsplit_once(':') {
        Some((host, port)) if !host.is_empty() && port.bytes().all(|b| b.is_ascii_digit()) => {
            Some((host.to_string(), port.parse::<u16>().ok()))
        }
        _ => Some((host_port.to_string(), None)),
    }
}

/// Rejects characters that could break a SIP line or smuggle a header.
pub fn reject_controls(value: &str) -> Result<(), AddressError> {
    if value
        .bytes()
        .any(|byte| byte == b'\r' || byte == b'\n' || byte == 0)
    {
        return Err(AddressError("control character in address".into()));
    }
    Ok(())
}

fn split_uri_params(value: &str) -> (&str, &str) {
    // Without angle brackets the URI and header parameters are ambiguous.
    // Every place Sipdroid needs this (From/To) has no URI parameters.
    match value.find(';') {
        Some(index) => (&value[..index], &value[index..]),
        None => (value, ""),
    }
}

fn take_quoted(input: &str) -> Result<(String, &str), AddressError> {
    let mut chars = input.char_indices();
    chars.next();
    let mut output = String::new();
    let mut escaped = false;
    for (index, ch) in chars {
        if escaped {
            output.push(ch);
            escaped = false;
            continue;
        }
        match ch {
            '\\' => escaped = true,
            '"' => return Ok((output, &input[index + 1..])),
            _ => output.push(ch),
        }
    }
    Err(AddressError("unterminated quoted string".into()))
}

fn unquote(value: &str) -> Result<String, AddressError> {
    let value = value.trim();
    if value.starts_with('"') {
        let (quoted, rest) = take_quoted(value)?;
        if !rest.trim().is_empty() {
            return Err(AddressError("trailing data after quoted string".into()));
        }
        Ok(quoted)
    } else {
        Ok(value.to_string())
    }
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

    #[test]
    fn parses_name_addr_and_tag() {
        let address = Address::parse(
            "\"Alice A\" <sip:alice@example.com;transport=udp>;tag=abc123;foo=\"a;b\"",
        )
        .unwrap();
        assert_eq!(address.display_name.as_deref(), Some("Alice A"));
        assert_eq!(address.uri, "sip:alice@example.com;transport=udp");
        assert_eq!(address.tag(), Some("abc123"));
        assert_eq!(address.param("foo"), Some("a;b"));
        assert_eq!(address.user(), Some("alice"));
    }

    #[test]
    fn parses_bare_uri_and_quoted_escapes() {
        let address = Address::parse("sip:100@10.0.0.1:5060;tag=x").unwrap();
        assert_eq!(address.display_name, None);
        assert_eq!(address.uri, "sip:100@10.0.0.1:5060");
        assert_eq!(address.tag(), Some("x"));

        let quoted = Address::parse("\"A \\\"B\\\"\" <sip:a@b>").unwrap();
        assert_eq!(quoted.display_name.as_deref(), Some("A \"B\""));
    }

    #[test]
    fn adds_tag_only_when_missing() {
        assert_eq!(with_tag("<sip:a@b>", "t1"), "<sip:a@b>;tag=t1");
        assert_eq!(with_tag("<sip:a@b>;tag=t1", "t2"), "<sip:a@b>;tag=t1");
        assert_eq!(with_tag("sip:a@b;tag=t1", "t2"), "sip:a@b;tag=t1");
    }

    #[test]
    fn extracts_uri_hosts_and_via_params() {
        assert_eq!(
            uri_host_port("sip:alice@[2001:db8::1]:5070;transport=tcp"),
            Some(("2001:db8::1".into(), Some(5070)))
        );
        assert_eq!(
            uri_host_port("sip:example.com"),
            Some(("example.com".into(), None))
        );
        let params =
            via_params("SIP/2.0/UDP 10.0.0.2:5060;received=203.0.113.9;rport=62000;branch=z9hG4bK");
        assert_eq!(param(&params, "received"), Some("203.0.113.9"));
        assert_eq!(param(&params, "rport"), Some("62000"));
    }

    #[test]
    fn rejects_header_injection() {
        assert!(Address::parse("<sip:a@b>\r\nSubject: x").is_err());
        assert!(reject_controls("hello\nworld").is_err());
    }
}
