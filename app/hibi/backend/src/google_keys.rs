//! Refresh Google's public signing keys independently of sign-in traffic.

use crate::google_auth::GoogleVerifier;
use jsonwebtoken::jwk::JwkSet;
use std::{
    io::{self, Read},
    net::Ipv6Addr,
    sync::Arc,
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use ureq::{
    Agent, Proxy,
    http::{HeaderMap, StatusCode, Uri, header},
    tls::{RootCerts, TlsConfig},
};

const GOOGLE_KEYS_URL: &str = "https://www.googleapis.com/oauth2/v3/certs";
const MAX_BODY: u64 = 64 * 1024;
const MAX_KEYS: usize = 16;
const MAX_FRESHNESS: u64 = 6 * 60 * 60;
const MIN_REFRESH_DELAY: u64 = 15;
const MAX_REFRESH_DELAY: u64 = 60 * 60;
const FAILURE_DELAY: Duration = Duration::from_secs(30);

pub(crate) struct Config {
    proxy: Proxy,
}

impl Config {
    /// Accept an explicit HTTP proxy origin (with a port and no credentials).
    pub(crate) fn new(origin: &str) -> Result<Self, &'static str> {
        const INVALID: &str = "expected an explicit HTTP proxy origin with a nonzero port";
        let authority = origin.strip_prefix("http://").ok_or(INVALID)?;
        let authority = authority.strip_suffix('/').unwrap_or(authority);
        if authority.contains(['/', '?', '#', '@']) {
            return Err(INVALID);
        }
        let uri: Uri = origin.parse().map_err(|_| INVALID)?;
        if uri.port_u16().is_none_or(|port| port == 0) || !uri.host().is_some_and(valid_proxy_host)
        {
            return Err(INVALID);
        }
        let proxy = Proxy::new(origin).map_err(|_| INVALID)?;
        Ok(Self { proxy })
    }

    pub(crate) fn agent(self) -> Agent {
        ureq::config::Config::builder()
            // Explicit proxy has no NO_PROXY bypass or local resolution of Google.
            .proxy(Some(self.proxy))
            .https_only(true)
            .max_redirects(0)
            .max_idle_connections(0)
            .timeout_global(Some(Duration::from_secs(10)))
            .timeout_connect(Some(Duration::from_secs(5)))
            .max_response_header_size(16 * 1024)
            .tls_config(TlsConfig::builder().root_certs(RootCerts::WebPki).build())
            .build()
            .new_agent()
    }
}

fn valid_proxy_host(host: &str) -> bool {
    if let Some(ip) = host.strip_prefix('[').and_then(|ip| ip.strip_suffix(']')) {
        return ip.parse::<Ipv6Addr>().is_ok();
    }
    let dns = host.strip_suffix('.').unwrap_or(host);
    dns.len() <= 253
        && dns.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

/// Start without waiting for the network. An empty or expired verifier refuses
/// new Google assertions; the worker does not participate in Hibi session checks.
pub(crate) fn start(verifier: Arc<GoogleVerifier>, config: Config) -> io::Result<()> {
    thread::Builder::new()
        .name("hibi-google-keys".to_owned())
        .spawn(move || {
            let agent = config.agent();
            loop {
                let delay = match refresh(&agent, &verifier) {
                    Ok(delay) => delay,
                    Err(reason) => {
                        // Never log the URL of the configured proxy, server data, or raw errors.
                        eprintln!("Google signing keys refresh failed: {reason}");
                        FAILURE_DELAY
                    }
                };
                thread::sleep(delay);
            }
        })?;
    Ok(())
}

fn unix_seconds() -> Result<u64, &'static str> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .map_err(|_| "clock unavailable")
}

fn refresh(agent: &Agent, verifier: &GoogleVerifier) -> Result<Duration, &'static str> {
    // Counting freshness from before the request conservatively includes time
    // in transit and spent reading and validating the response.
    let started_at = unix_seconds()?;
    let mut response = agent
        .get(GOOGLE_KEYS_URL)
        .header(header::ACCEPT, "application/json")
        .call()
        .map_err(|_| "HTTPS request failed")?;
    if response.status() != StatusCode::OK {
        return Err("unexpected HTTPS status");
    }
    let expires_at = started_at + freshness(response.headers())?;
    let keys = parse_keys(response.body_mut().as_reader())?;
    verifier
        .set_keys(keys, expires_at)
        .map_err(|_| "unusable signing key snapshot")?;
    let remaining = expires_at.saturating_sub(unix_seconds()?);
    Ok(Duration::from_secs(
        (remaining / 2).clamp(MIN_REFRESH_DELAY, MAX_REFRESH_DELAY),
    ))
}

fn parse_keys(body: impl Read) -> Result<JwkSet, &'static str> {
    let mut bytes = Vec::new();
    body.take(MAX_BODY + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "could not read signing keys")?;
    if bytes.len() as u64 > MAX_BODY {
        return Err("signing key response exceeds size limit");
    }
    let jwks: JwkSet = serde_json::from_slice(&bytes).map_err(|_| "invalid JWKS document")?;
    if !(1..=MAX_KEYS).contains(&jwks.keys.len()) {
        return Err("unexpected signing key count");
    }
    Ok(jwks)
}

fn delta_seconds(value: &str) -> Option<u64> {
    (!value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()))
        .then(|| value.parse().ok())
        .flatten()
}

fn freshness(headers: &HeaderMap) -> Result<u64, &'static str> {
    const INVALID: &str = "invalid signing key cache metadata";
    let mut max_age = None;
    for value in headers.get_all(header::CACHE_CONTROL) {
        let mut quoted = false;
        let mut escaped = false;
        // Commas in quoted extensions do not introduce cache directives.
        for directive in value.to_str().map_err(|_| INVALID)?.split(|ch| {
            if escaped {
                escaped = false;
            } else if quoted && ch == '\\' {
                escaped = true;
            } else if ch == '"' {
                quoted = !quoted;
            } else if ch == ',' && !quoted {
                return true;
            }
            false
        }) {
            let (name, argument) = directive.split_once('=').unwrap_or((directive, ""));
            let name = name.trim();
            if name.eq_ignore_ascii_case("no-store") || name.eq_ignore_ascii_case("no-cache") {
                return Err(INVALID);
            }
            if name.eq_ignore_ascii_case("max-age") {
                if max_age.is_some() {
                    return Err(INVALID);
                }
                let argument = argument.trim();
                let seconds = argument
                    .strip_prefix('"')
                    .and_then(|value| value.strip_suffix('"'))
                    .unwrap_or(argument);
                max_age = Some(delta_seconds(seconds).ok_or(INVALID)?);
            }
        }
        if quoted {
            return Err(INVALID);
        }
    }
    let mut ages = headers.get_all(header::AGE).iter();
    let age = match ages.next() {
        Some(value) => delta_seconds(value.to_str().map_err(|_| INVALID)?.trim()).ok_or(INVALID)?,
        None => 0,
    };
    if ages.next().is_some() {
        return Err(INVALID);
    }
    let remaining = max_age.ok_or(INVALID)?.saturating_sub(age);
    if remaining == 0 {
        return Err("signing key response is stale");
    }
    Ok(remaining.min(MAX_FRESHNESS))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::{BufRead, BufReader, Write},
        net::TcpListener,
        time::Instant,
    };
    use ureq::http::HeaderValue;

    #[test]
    fn requires_an_explicit_http_proxy_origin() {
        for origin in [
            "http://hibi-google-keys-proxy.hibi.svc.cluster.local:3128",
            "http://127.0.0.1:8080/",
            "http://[::1]:8080",
        ] {
            let proxy = Config::new(origin).unwrap().proxy;
            assert!(!proxy.resolve_target());
            assert!(!proxy.is_from_env());
        }
        for invalid in [
            "",
            "proxy:3128",
            "https://proxy:3128",
            "http://proxy",
            "http://proxy:0",
            "http://proxy:65536",
            "http://proxy:3128/wrong",
            "http://proxy:3128/?query",
            "http://proxy:3128/#fragment",
            "http://user@proxy:3128",
            "http://proxy..local:3128",
        ] {
            assert!(Config::new(invalid).is_err(), "accepted {invalid:?}");
        }
    }

    #[test]
    fn connects_only_to_the_fixed_google_authority_through_the_explicit_proxy() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let config = Config::new(&format!("http://{}", listener.local_addr().unwrap())).unwrap();
        let proxy = thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(5);
            let (mut stream, _) = loop {
                match listener.accept() {
                    Ok(connection) => break connection,
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                        assert!(
                            Instant::now() < deadline,
                            "no CONNECT received by the proxy"
                        );
                        thread::sleep(Duration::from_millis(10));
                    }
                    Err(error) => panic!("proxy accept failed: {error}"),
                }
            };
            stream.set_nonblocking(false).unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            let mut reader = BufReader::new(&mut stream);
            let mut line = String::new();
            reader.read_line(&mut line).unwrap();
            assert_eq!(line, "CONNECT www.googleapis.com:443 HTTP/1.1\r\n");
            loop {
                line.clear();
                assert_ne!(reader.read_line(&mut line).unwrap(), 0);
                if line == "\r\n" {
                    break;
                }
                assert!(
                    !line
                        .to_ascii_lowercase()
                        .starts_with("proxy-authorization:")
                );
            }
            stream
                .write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                .unwrap();
        });
        let verifier = GoogleVerifier::new("fixture-server", "fixture-android").unwrap();
        assert!(refresh(&config.agent(), &verifier).is_err());
        proxy.join().unwrap();
    }

    fn cache_control(value: &'static str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static(value));
        headers
    }

    #[test]
    fn honors_age_and_caps_only_the_remaining_freshness() {
        let mut headers =
            cache_control(r#"public, ext="a\", b", MAX-AGE="50000", must-revalidate"#);
        headers.insert(header::AGE, HeaderValue::from_static("49980"));
        assert_eq!(freshness(&headers), Ok(20));
        headers.remove(header::AGE);
        assert_eq!(freshness(&headers), Ok(MAX_FRESHNESS));
        headers.insert(header::AGE, HeaderValue::from_static("50000"));
        assert!(freshness(&headers).is_err());
    }

    #[test]
    fn rejects_stale_or_ambiguous_cache_metadata() {
        for invalid in [
            "public",
            "max-age=0",
            "max-age=+5",
            "max-age=-5",
            "max-age=18446744073709551616",
            "max-age=13, max-age=15",
            "max-age=100, no-store",
            "max-age=100, no-cache",
            r#"extension="x,max-age=300,y""#,
        ] {
            assert!(
                freshness(&cache_control(invalid)).is_err(),
                "accepted {invalid}"
            );
        }
        let mut headers = cache_control("max-age=60");
        headers.insert(header::AGE, HeaderValue::from_static("garbled"));
        assert!(freshness(&headers).is_err());
        headers.insert(header::AGE, HeaderValue::from_static("23"));
        headers.append(header::AGE, HeaderValue::from_static("24"));
        assert!(freshness(&headers).is_err());
        headers.remove(header::AGE);
        headers.append(
            header::CACHE_CONTROL,
            HeaderValue::from_static("max-age=30"),
        );
        assert!(freshness(&headers).is_err());
    }

    #[test]
    fn body_parser_requires_a_bounded_jwks_document() {
        let key = r#"{"kty":"RSA","n":"Aw","e":"AQAB","kid":"fixture"}"#;
        let body = format!(r#"{{"keys":[{key}]}}"#);
        assert_eq!(parse_keys(body.as_bytes()).unwrap().keys.len(), 1);
        let mut padded = body.into_bytes();
        padded.resize(MAX_BODY as usize, b' ');
        assert!(parse_keys(padded.as_slice()).is_ok());
        padded.push(b' ');
        assert!(parse_keys(padded.as_slice()).is_err());
        let too_many = format!(r#"{{"keys":[{}]}}"#, [key; MAX_KEYS + 1].join(","));
        assert!(parse_keys(too_many.as_bytes()).is_err());
        for invalid in ["{}", r#"{"keys":[]}"#, r#"{"keys":["#] {
            assert!(parse_keys(invalid.as_bytes()).is_err());
        }
    }
}
