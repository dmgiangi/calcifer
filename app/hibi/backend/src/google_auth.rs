use aws_lc_rs::signature::{RSA_PKCS1_2048_8192_SHA256, RsaPublicKeyComponents};
use jsonwebtoken::{
    Algorithm, DecodingKey, DecodingKeyKind, Validation, decode, decode_header,
    jwk::{AlgorithmParameters, JwkSet, KeyAlgorithm, KeyOperations, PublicKeyUse},
};
use serde::{Deserialize, Deserializer};
use std::{
    collections::{HashMap, hash_map::Entry},
    sync::RwLock,
    time::{SystemTime, UNIX_EPOCH},
};

/// Use this issuer for identity bindings regardless of the spelling in the assertion.
pub(crate) const GOOGLE_ISSUER: &str = "https://accounts.google.com";
const LEGACY_GOOGLE_ISSUER: &str = "accounts.google.com";
// Allow a small difference between Google's and Hibi's clocks, but never extend
// the expiry of an assertion, signing-key snapshot, or Hibi challenge.
const FUTURE_LEEWAY: u64 = 30;

pub(crate) struct GoogleVerifier {
    android_client_id: String,
    server_client_id: String,
    validation: Validation,
    snapshot: RwLock<Option<KeySnapshot>>,
}

pub(crate) struct DeletionWebAudience {
    client_id: String,
    validation: Validation,
}

impl DeletionWebAudience {
    pub(crate) fn client_id(&self) -> &str {
        &self.client_id
    }
}

struct KeySnapshot {
    keys: HashMap<String, DecodingKey>,
    expires_at: u64,
}

/// Verified Google identity and nonce, not a Hibi session or admission decision.
/// The caller must still match and atomically consume the outstanding challenge.
pub(crate) struct GoogleAssertion {
    pub(crate) subject: String,
    pub(crate) nonce: String,
}

#[derive(Deserialize)]
struct Claims {
    // jsonwebtoken checks the allowed issuers; require a single issuer string.
    #[serde(rename = "iss")]
    _issuer: String,
    aud: Audience,
    sub: String,
    exp: u64,
    iat: u64,
    #[serde(default, deserialize_with = "present")]
    nbf: Option<u64>,
    #[serde(default, deserialize_with = "present")]
    azp: Option<String>,
    nonce: String,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Audience {
    Single(String),
    List([String; 1]),
}

impl Audience {
    fn only(&self) -> &str {
        match self {
            Self::Single(audience) | Self::List([audience]) => audience,
        }
    }
}

// Missing is allowed for optional claims; a present null is not a typed value.
fn present<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    input: D,
) -> Result<Option<T>, D::Error> {
    T::deserialize(input).map(Some)
}

fn unix_seconds() -> Option<u64> {
    Some(SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs())
}

fn is_visible_ascii(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|byte| byte.is_ascii_graphic())
}

fn is_nonce(value: &str) -> bool {
    (1..=128).contains(&value.len())
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
}

fn validate_key(key: &DecodingKey) -> Result<(), &'static str> {
    let DecodingKeyKind::RsaModulusExponent { n, e } = key.kind() else {
        return Err("expected an RSA signing key");
    };
    // Base64url decoding alone accepts integers that are not usable RSA keys.
    // Check canonical unsigned integers, AWS-LC's RS256 modulus range, and a
    // bounded odd public exponent greater than one before parsing the key.
    if !(256..=1024).contains(&n.len())
        || n[0] == 0
        || (n.len() == 256 && n[0] < 128)
        || n[n.len() - 1] & 1 == 0
        || !(1..=4).contains(&e.len())
        || e[0] == 0
        || e.as_slice() == [1]
        || e[e.len() - 1] & 1 == 0
    {
        return Err("invalid RSA signing key components");
    }
    RsaPublicKeyComponents { n, e }
        .to_parsed_public_key(&RSA_PKCS1_2048_8192_SHA256)
        .map_err(|_| "invalid RSA signing key")?;
    Ok(())
}

impl GoogleVerifier {
    pub(crate) fn new(
        server_client_id: &str,
        android_client_id: &str,
    ) -> Result<Self, &'static str> {
        if !is_visible_ascii(server_client_id)
            || !is_visible_ascii(android_client_id)
            || server_client_id == android_client_id
        {
            return Err("expected distinct Google server and Android client IDs");
        }
        Ok(Self {
            android_client_id: android_client_id.to_owned(),
            server_client_id: server_client_id.to_owned(),
            validation: Self::validation(server_client_id),
            snapshot: RwLock::new(None),
        })
    }

    pub(crate) fn deletion_web_audience(
        &self,
        client_id: &str,
    ) -> Result<DeletionWebAudience, &'static str> {
        if !is_visible_ascii(client_id)
            || client_id == self.server_client_id
            || client_id == self.android_client_id
        {
            return Err("expected a dedicated Google account deletion web client ID");
        }
        Ok(DeletionWebAudience {
            client_id: client_id.to_owned(),
            validation: Self::validation(client_id),
        })
    }

    fn validation(client_id: &str) -> Validation {
        let mut validation = Validation::new(Algorithm::RS256);
        validation.set_issuer(&[GOOGLE_ISSUER, LEGACY_GOOGLE_ISSUER]);
        validation.set_audience(&[client_id]);
        validation.set_required_spec_claims(&["exp", "iss", "aud", "sub"]);
        // Check all times below with the same (injectable) clock, enforcing a
        // strict expiry and allowing skew only for future issuance/not-before.
        validation.validate_exp = false;
        validation
    }

    /// Install keys only from the caller's authenticated, trusted Google key
    /// source (or isolated fixture). This method validates key structure, not provenance.
    /// `expires_at` is the exclusive UTC Unix timestamp in seconds, derived by
    /// the caller from the trusted response's freshness deadline, never from a token.
    /// An invalid update leaves the last snapshot unchanged, including its expiry.
    pub(crate) fn set_keys(&self, jwks: JwkSet, expires_at: u64) -> Result<(), &'static str> {
        self.set_keys_with_clock(jwks, expires_at, unix_seconds)
    }

    fn set_keys_with_clock(
        &self,
        jwks: JwkSet,
        expires_at: u64,
        now: impl FnOnce() -> Option<u64>,
    ) -> Result<(), &'static str> {
        let mut keys = HashMap::new();
        for key in jwks.keys {
            if !matches!(key.algorithm, AlgorithmParameters::RSA(_))
                || key
                    .common
                    .key_algorithm
                    .is_some_and(|alg| alg != KeyAlgorithm::RS256)
                || key
                    .common
                    .public_key_use
                    .as_ref()
                    .is_some_and(|use_| *use_ != PublicKeyUse::Signature)
                || key
                    .common
                    .key_operations
                    .as_deref()
                    .is_some_and(|ops| ops != [KeyOperations::Verify])
            {
                return Err("expected only RS256 verification keys");
            }
            let kid = key
                .common
                .key_id
                .as_deref()
                .filter(|id| is_visible_ascii(id))
                .ok_or("missing or invalid signing key ID")?;
            let Entry::Vacant(entry) = keys.entry(kid.to_owned()) else {
                return Err("duplicate signing key ID");
            };
            let decoder = DecodingKey::from_jwk(&key).map_err(|_| "invalid RSA signing key")?;
            validate_key(&decoder)?;
            entry.insert(decoder);
        }
        if keys.is_empty() {
            return Err("no trusted RS256 signing keys");
        }
        let mut snapshot = self
            .snapshot
            .write()
            .map_err(|_| "key snapshot unavailable")?;
        if expires_at <= now().ok_or("clock unavailable")? {
            return Err("signing key snapshot has expired");
        }
        *snapshot = Some(KeySnapshot { keys, expires_at });
        Ok(())
    }

    pub(crate) fn verify(&self, assertion: &str) -> Option<GoogleAssertion> {
        self.verify_at(assertion, unix_seconds()?)
    }

    pub(crate) fn verify_deletion_web(
        &self,
        assertion: &str,
        audience: &DeletionWebAudience,
    ) -> Option<GoogleAssertion> {
        self.verify_for(
            assertion,
            unix_seconds()?,
            &audience.validation,
            &audience.client_id,
            None,
        )
    }

    fn verify_at(&self, assertion: &str, now: u64) -> Option<GoogleAssertion> {
        self.verify_for(
            assertion,
            now,
            &self.validation,
            &self.server_client_id,
            Some(&self.android_client_id),
        )
    }

    fn verify_for(
        &self,
        assertion: &str,
        now: u64,
        validation: &Validation,
        audience: &str,
        additional_presenter: Option<&str>,
    ) -> Option<GoogleAssertion> {
        let header = decode_header(assertion).ok()?;
        // The header can name a key but cannot supply one or point to a source.
        if header.alg != Algorithm::RS256
            || header
                .typ
                .as_ref()
                .is_some_and(|typ| !typ.eq_ignore_ascii_case("JWT"))
            || header.jku.is_some()
            || header.jwk.is_some()
            || header.x5u.is_some()
            || header.x5c.is_some()
            || header.url.is_some()
            || header.crit.is_some()
        {
            return None;
        }
        let snapshot = self.snapshot.read().ok()?;
        let snapshot = snapshot
            .as_ref()
            .filter(|snapshot| now < snapshot.expires_at)?;
        let key = snapshot.keys.get(header.kid.as_deref()?)?;
        let claims = decode::<Claims>(assertion, key, validation).ok()?.claims;

        // Only the mobile flow allows a different presenter alongside its exact audience.
        let future = now.saturating_add(FUTURE_LEEWAY);
        if claims.aud.only() != audience
            || claims
                .azp
                .as_deref()
                .is_some_and(|azp| azp != audience && Some(azp) != additional_presenter)
            || claims.exp <= now
            || claims.iat == 0
            || claims.iat >= claims.exp
            || claims.iat > future
            || claims
                .nbf
                .is_some_and(|nbf| nbf > future || nbf >= claims.exp)
            || !is_visible_ascii(&claims.sub)
            || claims.sub.len() > 255
            || !is_nonce(&claims.nonce)
        {
            return None;
        }
        Some(GoogleAssertion {
            subject: claims.sub,
            nonce: claims.nonce,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use jsonwebtoken::{EncodingKey, Header, encode, jwk::Jwk};
    use serde_json::{Value, json};
    use std::{process::Command, sync::OnceLock};

    const SERVER: &str = "fixture-server.apps.example.test";
    const ANDROID: &str = "fixture-android.apps.example.test";
    const SUBJECT: &str = "fixture-subject";
    const NONCE: &str = "challenge_a-123";
    const NOW: u64 = 1_800_000_000;

    fn fixture_keys() -> &'static [EncodingKey; 2] {
        static KEYS: OnceLock<[EncodingKey; 2]> = OnceLock::new();
        KEYS.get_or_init(|| {
            std::array::from_fn(|_| {
                let fixture = Command::new("openssl")
                    .args([
                        "genpkey",
                        "-algorithm",
                        "RSA",
                        "-pkeyopt",
                        "rsa_keygen_bits:2048",
                    ])
                    .output()
                    .unwrap();
                assert!(fixture.status.success());
                EncodingKey::from_rsa_pem(&fixture.stdout).unwrap()
            })
        })
    }

    fn jwk(signer: usize, kid: &str) -> Jwk {
        let mut key = Jwk::from_encoding_key(&fixture_keys()[signer], Algorithm::RS256).unwrap();
        key.common.key_id = Some(kid.to_owned());
        key.common.public_key_use = Some(PublicKeyUse::Signature);
        key
    }

    fn verifier() -> GoogleVerifier {
        GoogleVerifier::new(SERVER, ANDROID).unwrap()
    }

    fn install(
        verifier: &GoogleVerifier,
        keys: Vec<Jwk>,
        expires_at: u64,
    ) -> Result<(), &'static str> {
        verifier.set_keys_with_clock(JwkSet { keys }, expires_at, || Some(NOW))
    }

    fn claims() -> Value {
        json!({
            "iss": GOOGLE_ISSUER, "aud": SERVER, "sub": SUBJECT,
            "exp": NOW + 120, "iat": NOW - 5, "nonce": NONCE,
            "email": "unused@example.test"
        })
    }

    fn header(kid: &str) -> Header {
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some(kid.to_owned());
        header
    }

    fn assertion(signer: usize, header: &Header, claims: &Value) -> String {
        encode(header, claims, &fixture_keys()[signer]).unwrap()
    }

    #[test]
    fn verifies_google_identity_and_nonce_for_either_issuer_and_configured_presenter() {
        let verifier = verifier();
        install(&verifier, vec![jwk(0, "current")], NOW + 60).unwrap();
        let header = header("current");
        for issuer in [GOOGLE_ISSUER, LEGACY_GOOGLE_ISSUER] {
            for azp in [None, Some(SERVER), Some(ANDROID)] {
                let mut claims = claims();
                claims["iss"] = json!(issuer);
                if let Some(azp) = azp {
                    claims["azp"] = json!(azp);
                    claims["aud"] = json!([SERVER]);
                }
                let verified = verifier
                    .verify_at(&assertion(0, &header, &claims), NOW)
                    .unwrap();
                assert_eq!(verified.subject, SUBJECT);
                assert_eq!(verified.nonce, NONCE);
            }
        }
    }

    #[test]
    fn rejects_untrusted_signers_and_headers() {
        let verifier = verifier();
        let claims = claims();
        let trusted = header("current");
        let valid = assertion(0, &trusted, &claims);
        assert!(verifier.verify_at(&valid, NOW).is_none());
        install(&verifier, vec![jwk(0, "current")], NOW + 60).unwrap();
        assert!(
            verifier
                .verify_at(&assertion(1, &trusted, &claims), NOW)
                .is_none()
        );
        assert!(
            verifier
                .verify_at(&assertion(0, &header("unknown"), &claims), NOW)
                .is_none()
        );
        let mut missing_kid = trusted.clone();
        missing_kid.kid = None;
        let mut wrong_alg = trusted.clone();
        wrong_alg.alg = Algorithm::RS384;
        let mut wrong_type = trusted.clone();
        wrong_type.typ = Some("at+jwt".to_owned());
        let mut embedded = trusted.clone();
        embedded.jwk = Some(jwk(1, "current"));
        let mut remote = trusted;
        remote.jku = Some("https://untrusted.example.test/keys".to_owned());
        for header in [missing_kid, wrong_alg, wrong_type, embedded, remote] {
            assert!(
                verifier
                    .verify_at(&assertion(0, &header, &claims), NOW)
                    .is_none()
            );
        }
    }

    #[test]
    fn rejects_wrong_or_malformed_claims() {
        let verifier = verifier();
        install(&verifier, vec![jwk(0, "current")], NOW + 60).unwrap();
        let header = header("current");
        let cases = [
            ("aud", json!(ANDROID)),
            ("aud", json!([SERVER, ANDROID])),
            ("aud", json!([SERVER, SERVER])),
            ("iss", json!("https://accounts.google.com/")),
            ("iss", json!([GOOGLE_ISSUER])),
            ("azp", json!("another-client.example.test")),
            ("azp", Value::Null),
            ("sub", json!("")),
            ("sub", json!(" ")),
            ("nonce", json!("")),
            ("nonce", json!(42)),
            ("nonce", json!("not a challenge")),
            ("nonce", json!("_".repeat(129))),
            ("exp", json!(NOW)),
            ("exp", json!(NOW - 1)),
            ("exp", json!(-1)),
            ("exp", json!("1800000100")),
            ("iat", json!(0)),
            ("iat", json!(NOW + FUTURE_LEEWAY + 1)),
            ("nbf", json!(NOW + FUTURE_LEEWAY + 1)),
            ("nbf", Value::Null),
        ];
        for (claim, value) in cases {
            let mut claims = claims();
            claims[claim] = value;
            assert!(
                verifier
                    .verify_at(&assertion(0, &header, &claims), NOW)
                    .is_none(),
                "accepted invalid {claim}"
            );
        }
        for claim in ["iss", "aud", "sub", "nonce", "exp", "iat"] {
            let mut claims = claims();
            claims.as_object_mut().unwrap().remove(claim);
            assert!(
                verifier
                    .verify_at(&assertion(0, &header, &claims), NOW)
                    .is_none(),
                "accepted missing {claim}"
            );
        }
    }

    #[test]
    fn only_allows_bounded_future_skew_with_a_coherent_lifetime() {
        let verifier = verifier();
        install(&verifier, vec![jwk(0, "current")], NOW + 60).unwrap();
        let header = header("current");
        let mut claims = claims();
        claims["iat"] = json!(NOW + FUTURE_LEEWAY);
        claims["nbf"] = json!(NOW + FUTURE_LEEWAY);
        assert!(
            verifier
                .verify_at(&assertion(0, &header, &claims), NOW)
                .is_some()
        );
        claims["exp"] = claims["iat"].clone();
        assert!(
            verifier
                .verify_at(&assertion(0, &header, &claims), NOW)
                .is_none()
        );
    }

    #[test]
    fn rotation_replaces_the_whole_snapshot_and_fails_closed_at_key_expiry() {
        let verifier = verifier();
        let old_key = jwk(0, "old");
        let new_key = jwk(1, "new");
        let old = assertion(0, &header("old"), &claims());
        let new = assertion(1, &header("new"), &claims());
        install(&verifier, vec![old_key.clone()], NOW + 30).unwrap();
        assert!(verifier.verify_at(&old, NOW).is_some());
        assert!(verifier.verify_at(&new, NOW).is_none());
        install(&verifier, vec![old_key, new_key.clone()], NOW + 30).unwrap();
        assert!(verifier.verify_at(&old, NOW).is_some());
        assert!(verifier.verify_at(&new, NOW).is_some());
        install(&verifier, vec![new_key], NOW + 30).unwrap();
        assert!(verifier.verify_at(&old, NOW).is_none());
        assert!(verifier.verify_at(&new, NOW + 29).is_some());
        assert!(verifier.verify_at(&new, NOW + 30).is_none());
    }

    #[test]
    fn bad_key_updates_never_replace_or_extend_the_last_good_snapshot() {
        let verifier = verifier();
        install(&verifier, vec![jwk(0, "current")], NOW + 30).unwrap();
        let replacement = jwk(1, "new");
        let key_with = |field: &str, value: Value| {
            let mut key = serde_json::to_value(&replacement).unwrap();
            key[field] = value;
            serde_json::from_value::<Jwk>(key).unwrap()
        };
        let ambiguous = vec![replacement.clone(), jwk(0, "new")];
        assert!(install(&verifier, ambiguous, NOW + 90).is_err());
        assert!(install(&verifier, vec![replacement.clone()], NOW).is_err());
        assert!(install(&verifier, vec![], NOW + 90).is_err());
        for invalid in [
            key_with("kid", Value::Null),
            key_with("kid", json!(" ")),
            key_with("alg", json!("RS384")),
            key_with("use", json!("enc")),
            key_with("key_ops", json!(["sign"])),
            key_with("n", json!("!")),
            key_with("n", json!("Aw")),
            key_with("e", json!("")),
            key_with("e", json!("AQ")),
            key_with("e", json!("Ag")),
            serde_json::from_value(json!({"kty":"oct", "kid":"symmetric", "k":"AQ"})).unwrap(),
        ] {
            let candidate = jwk(0, "candidate");
            assert!(install(&verifier, vec![candidate, invalid], NOW + 90).is_err());
        }
        let old = assertion(0, &header("current"), &claims());
        let new = assertion(1, &header("new"), &claims());
        let candidate = assertion(0, &header("candidate"), &claims());
        assert!(verifier.verify_at(&new, NOW).is_none());
        assert!(verifier.verify_at(&candidate, NOW).is_none());
        assert!(verifier.verify_at(&old, NOW + 29).is_some());
        assert!(verifier.verify_at(&old, NOW + 30).is_none());
    }

    #[test]
    fn public_interface_uses_wall_clock() {
        let verifier = verifier();
        let now = unix_seconds().unwrap();
        let mut claims = claims();
        claims["iat"] = json!(now);
        claims["exp"] = json!(now + 120);
        verifier
            .set_keys(
                JwkSet {
                    keys: vec![jwk(0, "current")],
                },
                now + 120,
            )
            .unwrap();
        assert!(
            verifier
                .verify(&assertion(0, &header("current"), &claims))
                .is_some()
        );
    }
}
