//! RSA signing material and JWT verification.

use jsonwebtoken::{
    Algorithm, DecodingKey, EncodingKey, Header, Validation, decode, encode, get_current_timestamp,
    jwk::{Jwk, JwkSet, PublicKeyUse},
};
use serde::{Serialize, de::DeserializeOwned};

pub const KEY_ID: &str = "calcifer-auth";

// Keep the encoding key private and expose only its public projection.
pub struct SigningKey {
    encoding: EncodingKey,
    decoding: DecodingKey,
    public: Jwk,
}

impl SigningKey {
    pub fn from_pem(pem: &[u8]) -> jsonwebtoken::errors::Result<Self> {
        let encoding = EncodingKey::from_rsa_pem(pem)?;
        // This also makes the selected backend parse the RSA private key, rather than
        // treating a PEM envelope alone as proof of a usable key.
        let mut public = Jwk::from_encoding_key(&encoding, Algorithm::RS256)?;
        public.common.key_id = Some(KEY_ID.to_owned());
        public.common.public_key_use = Some(PublicKeyUse::Signature);
        let decoding = DecodingKey::from_jwk(&public)?;
        Ok(Self {
            encoding,
            decoding,
            public,
        })
    }

    pub fn jwks(&self) -> JwkSet {
        JwkSet {
            keys: vec![self.public.clone()],
        }
    }

    pub fn sign(&self, claims: &impl Serialize) -> jsonwebtoken::errors::Result<String> {
        self.sign_with_type(claims, "JWT")
    }

    pub(crate) fn sign_with_type(
        &self,
        claims: &impl Serialize,
        typ: &str,
    ) -> jsonwebtoken::errors::Result<String> {
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some(KEY_ID.to_owned());
        header.typ = Some(typ.to_owned());
        encode(&header, claims, &self.encoding)
    }

    /// Callers still enforce the endpoint's subject, role and scope policy.
    pub fn verify<T: DeserializeOwned>(
        &self,
        jwt: &str,
        issuer: &str,
        audience: &str,
    ) -> jsonwebtoken::errors::Result<T> {
        self.verify_audiences(jwt, issuer, &[audience])
    }

    pub(crate) fn verify_audiences<T: DeserializeOwned>(
        &self,
        jwt: &str,
        issuer: &str,
        audiences: &[&str],
    ) -> jsonwebtoken::errors::Result<T> {
        use jsonwebtoken::errors::ErrorKind;
        if audiences.is_empty() {
            return Err(ErrorKind::InvalidAudience.into());
        }
        let mut validation = Validation::new(Algorithm::RS256);
        validation.set_issuer(&[issuer]);
        validation.set_audience(audiences);
        validation.set_required_spec_claims(&["exp", "iss", "aud", "sub"]);
        validation.validate_nbf = true;
        validation.leeway = 0;
        validation.reject_tokens_expiring_in_less_than = 1;
        let validated = decode::<T>(jwt, &self.decoding, &validation)?;
        if validated.header.kid.as_deref() != Some(KEY_ID) {
            return Err(ErrorKind::InvalidKeyFormat.into());
        }
        Ok(validated.claims)
    }
}

/// NumericDate uses seconds, so don't emit tokens with a subsecond lifetime.
pub(crate) fn token_times(ttl: std::time::Duration) -> Option<(u64, u64)> {
    let now = get_current_timestamp();
    let lifetime = ttl.as_secs();
    (lifetime != 0)
        .then(|| now.checked_add(lifetime).map(|exp| (now, exp)))
        .flatten()
}

#[cfg(test)]
pub(crate) fn fixture_pem() -> &'static [u8] {
    use std::{process::Command, sync::OnceLock};
    static KEY: OnceLock<Vec<u8>> = OnceLock::new();
    KEY.get_or_init(|| {
        let result = Command::new("openssl")
            .args([
                "genpkey",
                "-algorithm",
                "RSA",
                "-pkeyopt",
                "rsa_keygen_bits:2048",
            ])
            .output()
            .expect("OpenSSL is required for the RSA test fixture");
        assert!(
            result.status.success(),
            "failed to generate the temporary RSA fixture"
        );
        result.stdout
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};

    #[test]
    fn publishes_only_the_public_jwk_and_checks_token_context() {
        let key = SigningKey::from_pem(fixture_pem()).unwrap();
        let jwks = serde_json::to_value(key.jwks()).unwrap();
        let jwk = &jwks["keys"][0];
        assert_eq!(jwk["kid"], KEY_ID);
        assert_eq!(jwk["kty"], "RSA");
        assert!(jwk.get("n").is_some() && jwk.get("e").is_some());
        for member in ["d", "p", "q", "dp", "dq", "qi", "oth"] {
            assert!(jwk.get(member).is_none());
        }
        let issuer = "https://auth.example.test";
        let claims = json!({"iss": issuer, "sub": "fixture-machine", "aud": ["grafana"],
                           "exp": get_current_timestamp() + 300});
        let token = key.sign(&claims).unwrap();
        assert_eq!(
            key.verify::<Value>(&token, issuer, "grafana").unwrap(),
            claims
        );
        assert!(
            key.verify::<Value>(&token, issuer, "other-audience")
                .is_err()
        );
        assert!(
            key.verify::<Value>(&token, "https://other.example.test", "grafana")
                .is_err()
        );

        let expired = key
            .sign(
                &json!({"iss": issuer, "sub": "fixture-machine", "aud": "grafana",
                                       "exp": get_current_timestamp() - 1}),
            )
            .unwrap();
        assert!(key.verify::<Value>(&expired, issuer, "grafana").is_err());
    }
}
