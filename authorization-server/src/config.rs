//! Authorization server configuration. Errors name settings, never their values.

use crate::keys::SigningKey;
use axum::http::Uri;
use serde::Deserialize;
use std::{
    collections::{BTreeMap, BTreeSet},
    fmt, fs, io,
    path::Path,
    time::Duration,
};

const CATALOG_PATH: &str = "/etc/calcifer/identity/clients.yaml";
const KEY_LOCATION: &str = "file:/var/run/secrets/authorization-server/jwt-private-key.pem";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ConfigError(&'static str);

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for ConfigError {}

// Intentionally not Debug or Serialize: these types carry mounted credentials.
pub struct Config {
    pub issuer: String,
    pub signing_key: SigningKey,
    pub google_client_id: String,
    pub google_client_secret: String,
    pub grafana_api_client_id: String,
    pub groups: BTreeSet<String>,
    pub users: BTreeMap<String, User>,
    pub clients: BTreeMap<String, Client>,
    pub local_login: Option<LocalLogin>,
    pub state: StateConfig,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CatalogFile {
    identity: Catalog,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Catalog {
    groups: BTreeSet<String>,
    users: BTreeMap<String, User>,
    #[serde(default)]
    clients: BTreeMap<String, Client>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "kebab-case")]
pub struct User {
    pub email: Option<String>,
    local_username: Option<String>,
    password_hash_env: Option<String>,
    pub canonical_subject: String,
    pub groups: BTreeSet<String>,
    pub authentication_methods: BTreeSet<String>,
    #[serde(default)]
    pub roles: BTreeSet<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "kebab-case")]
pub struct Client {
    pub id: String,
    pub secret: Option<String>,
    #[serde(default)]
    pub redirect_uris: BTreeSet<String>,
    pub scopes: BTreeSet<String>,
    #[serde(default)]
    pub(crate) scope_descriptions: BTreeMap<String, String>,
    pub grant_types: BTreeSet<String>,
    #[serde(default)]
    pub authentication_methods: BTreeSet<String>,
    pub audience: Option<String>,
    #[serde(default)]
    pub require_proof_key: bool,
    pub access_token_ttl: Option<String>,
    #[serde(default)]
    pub allowed_groups: BTreeSet<String>,
    #[serde(default)]
    pub allowed_subjects: BTreeSet<String>,
    pub required_authentication_method: Option<String>,
}

impl Client {
    pub fn is_public(&self) -> bool {
        self.authentication_methods.contains("none")
    }

    pub(crate) fn enables_refresh(&self) -> bool {
        self.is_public() && self.grant_types.contains("refresh_token")
    }

    pub(crate) fn effective_audience(&self) -> &str {
        self.audience
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(&self.id)
    }

    pub(crate) fn token_ttl(&self, default: Duration) -> Duration {
        self.access_token_ttl
            .as_deref()
            .and_then(duration)
            .unwrap_or(default)
    }
}

pub struct LocalLogin(BTreeMap<String, LocalCredential>);

pub(crate) struct LocalCredential {
    pub subject: String,
    pub password_hash: String,
}

impl LocalLogin {
    pub(crate) fn credential(&self, username: &str) -> Option<&LocalCredential> {
        self.0.get(&normalize_username(username)?)
    }

    pub(crate) fn allows_subject(&self, subject: &str) -> bool {
        self.0.values().any(|entry| entry.subject == subject)
    }

    // Use a configured work factor for unmatched names, without testing a
    // submitted password against any other user's credential.
    pub(crate) fn dummy_hash(&self) -> &str {
        &self
            .0
            .values()
            .next()
            .expect("nonempty local login catalog")
            .password_hash
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Cloud,
    Home,
}

pub struct StateConfig {
    pub role: Role,
    pub redis: Option<RedisConfig>,
    pub failure_threshold: u32,
    pub probe_interval: Duration,
    pub minimum_isolation: Duration,
    pub stable_success: Duration,
    pub lease_ttl: Duration,
    pub gate_ttl: Duration,
    pub drain: Duration,
    pub cleanup_batch_size: u8,
    pub access_token_ttl: Duration,
    pub refresh_idle_ttl: Duration,
    pub refresh_absolute_ttl: Duration,
}

pub struct RedisConfig {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
    pub namespace: String,
}

impl Config {
    pub fn load() -> Result<Self, ConfigError> {
        Self::load_with(|key| std::env::var(key).ok(), |path| fs::read(path))
    }

    fn load_with(
        env: impl Fn(&str) -> Option<String>,
        read: impl Fn(&Path) -> io::Result<Vec<u8>>,
    ) -> Result<Self, ConfigError> {
        let issuer = required(&env, "AUTH_ISSUER")?;
        if !http_uri(&issuer).is_some_and(|uri| uri.path() == "/" && uri.query().is_none())
            || issuer.ends_with('/')
        {
            return Err(ConfigError(
                "AUTH_ISSUER must be an HTTP(S) origin without a trailing slash",
            ));
        }
        let catalog_path = value(&env, "AUTH_CLIENT_CATALOG", CATALOG_PATH);
        let catalog_bytes = read(Path::new(&catalog_path))
            .map_err(|_| ConfigError("cannot read identity catalog"))?;
        // YAML mappings reject duplicate keys; deserializing directly into a
        // BTreeMap would silently replace a previous user or client entry.
        let CatalogFile {
            identity: mut catalog,
        } = yaml_serde::from_slice::<yaml_serde::Value>(&catalog_bytes)
            .and_then(yaml_serde::from_value)
            .map_err(|_| ConfigError("invalid identity catalog YAML"))?;
        let subjects = validate_users(&catalog)?;
        let local_login = local_login(&env, &catalog.users)?;
        let grafana = grafana_client(&env, false)?;
        let grafana_api = grafana_client(&env, true)?;
        let grafana_api_client_id = grafana_api.id.clone();
        let mut clients = BTreeMap::new();
        for mut client in std::mem::take(&mut catalog.clients)
            .into_values()
            .chain([grafana, grafana_api])
        {
            validate_client(&mut client, &catalog.groups, &subjects)?;
            client.secret = client
                .secret
                .map(|secret| resolve_secret(&env, secret))
                .transpose()?;
            if clients.insert(client.id.clone(), client).is_some() {
                return Err(ConfigError("duplicate OAuth client ID"));
            }
        }
        let state = load_state(&env)?;
        let location = value(&env, "AUTH_SIGNING_KEY_LOCATION", KEY_LOCATION);
        let key_path = location.strip_prefix("file:").unwrap_or(&location);
        if !Path::new(key_path).is_absolute() {
            return Err(ConfigError(
                "AUTH_SIGNING_KEY_LOCATION must select a mounted file",
            ));
        }
        let signing_key_pem = read(Path::new(key_path))
            .map_err(|_| ConfigError("cannot read mounted signing key"))?;
        let signing_key = SigningKey::from_pem(&signing_key_pem)
            .map_err(|_| ConfigError("mounted signing key must be a usable RSA private key"))?;
        Ok(Self {
            issuer,
            signing_key,
            google_client_id: required(&env, "GOOGLE_CLIENT_ID")?,
            google_client_secret: required(&env, "GOOGLE_CLIENT_SECRET")?,
            grafana_api_client_id,
            groups: catalog.groups,
            users: catalog.users,
            clients,
            local_login,
            state,
        })
    }
}

fn value(env: &impl Fn(&str) -> Option<String>, name: &str, default: &str) -> String {
    env(name).unwrap_or_else(|| default.to_owned())
}

fn required(
    env: &impl Fn(&str) -> Option<String>,
    name: &'static str,
) -> Result<String, ConfigError> {
    env(name)
        .filter(|value| !value.trim().is_empty() && !value.starts_with("${"))
        .ok_or(ConfigError(name))
}

fn flag(env: &impl Fn(&str) -> Option<String>, name: &'static str) -> Result<bool, ConfigError> {
    value(env, name, "false")
        .to_ascii_lowercase()
        .parse()
        .map_err(|_| ConfigError(name))
}

fn http_uri(input: &str) -> Option<Uri> {
    let uri = input.parse::<Uri>().ok()?;
    match (uri.scheme_str(), uri.authority()) {
        (Some("http" | "https"), Some(authority))
            if !authority.host().is_empty()
                && !authority.as_str().contains('@')
                && !input.contains('#') =>
        {
            Some(uri)
        }
        _ => None,
    }
}

fn valid_label(value: &str) -> bool {
    let mut bytes = value.bytes();
    bytes.next().is_some_and(|byte| byte.is_ascii_lowercase())
        && bytes.all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-')
}

fn auth_method(method: &str) -> bool {
    matches!(method, "google" | "password")
}

fn normalize_username(name: &str) -> Option<String> {
    (!name.is_empty() && name.bytes().all(|b| b.is_ascii_graphic()))
        .then(|| name.to_ascii_lowercase())
}

fn valid_email(email: &str) -> bool {
    !email.chars().any(char::is_whitespace)
        && email.split_once('@').is_some_and(|(local, domain)| {
            !local.is_empty() && !domain.is_empty() && !domain.contains('@')
        })
}

fn validate_users(catalog: &Catalog) -> Result<BTreeSet<String>, ConfigError> {
    let mut subjects = BTreeSet::new();
    let mut emails = BTreeSet::new();
    if !catalog.groups.contains("admin")
        || !catalog.groups.iter().all(|s| valid_label(s))
        || catalog.users.is_empty()
    {
        return Err(ConfigError(
            "identity catalog must declare users and valid groups including admin",
        ));
    }
    for (name, user) in &catalog.users {
        let google = user.authentication_methods.contains("google");
        if name.trim().is_empty()
            || (google && user.email.is_none())
            || user.email.as_deref().is_some_and(|email| {
                !valid_email(email) || (google && !emails.insert(email.to_ascii_lowercase()))
            })
            || user.canonical_subject.trim().is_empty()
            || !subjects.insert(user.canonical_subject.clone())
            || user.groups.is_empty()
            || !user.groups.is_subset(&catalog.groups)
            || user.authentication_methods.is_empty()
            || !user.authentication_methods.iter().all(|s| auth_method(s))
            || !user.roles.iter().all(|s| valid_label(s))
            || (user.roles.contains("admin") && !user.groups.contains("admin"))
        {
            return Err(ConfigError(
                "invalid identity user or duplicate email or subject",
            ));
        }
    }
    Ok(subjects)
}

const LEGACY_USERNAME: &str = "AUTH_LOCAL_LOGIN_USERNAME";
const LEGACY_HASH: &str = "AUTH_LOCAL_LOGIN_PASSWORD_HASH";
const UNSUPPORTED_HASH: ConfigError =
    ConfigError("local password hash must use supported bcrypt or Argon2id parameters");

fn local_login(
    env: &impl Fn(&str) -> Option<String>,
    users: &BTreeMap<String, User>,
) -> Result<Option<LocalLogin>, ConfigError> {
    let enabled = flag(env, "AUTH_LOCAL_LOGIN_ENABLED")?;
    let requested_user = env(LEGACY_USERNAME);
    let per_user = users
        .values()
        .any(|user| user.local_username.is_some() || user.password_hash_env.is_some());
    if per_user {
        if requested_user.is_some() || env(LEGACY_HASH).is_some() {
            return Err(ConfigError(
                "cannot mix legacy and per-user local password configuration",
            ));
        }
        let mut accounts = BTreeMap::new();
        let mut references = BTreeSet::new();
        for user in users.values() {
            if !user.authentication_methods.contains("password") {
                if user.local_username.is_some() || user.password_hash_env.is_some() {
                    return Err(ConfigError(
                        "local password binding requires the password method",
                    ));
                }
                continue;
            }
            let username = user
                .local_username
                .as_deref()
                .and_then(normalize_username)
                .ok_or(ConfigError("password user requires a valid local-username"))?;
            let reference = user
                .password_hash_env
                .as_deref()
                .filter(|name| {
                    name.bytes()
                        .next()
                        .is_some_and(|b| b.is_ascii_uppercase() || b == b'_')
                        && name
                            .bytes()
                            .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b == b'_')
                })
                .ok_or(ConfigError(
                    "password user requires a valid password-hash-env reference",
                ))?;
            if accounts.contains_key(&username) || !references.insert(reference) {
                return Err(ConfigError(
                    "duplicate local username or password hash reference",
                ));
            }
            let value = env(reference)
                .filter(|value| !value.trim().is_empty())
                .ok_or(ConfigError("missing per-user local password hash"))?;
            accounts.insert(
                username,
                LocalCredential {
                    subject: user.canonical_subject.clone(),
                    password_hash: validated_password_hash(&value).ok_or(UNSUPPORTED_HASH)?,
                },
            );
        }
        let mut hashes = BTreeSet::new();
        if !accounts
            .values()
            .all(|entry| hashes.insert(&entry.password_hash))
        {
            return Err(ConfigError("duplicate per-user local password hash"));
        }
        return Ok(enabled.then_some(LocalLogin(accounts)));
    }
    if users
        .values()
        .any(|user| user.authentication_methods.contains("password") && user.email.is_none())
    {
        return Err(ConfigError(
            "password user without an email requires a per-user binding",
        ));
    }
    if !enabled {
        return Ok(None);
    }
    let requested_user = requested_user
        .as_deref()
        .map(|name| {
            normalize_username(name).ok_or(ConfigError("invalid AUTH_LOCAL_LOGIN_USERNAME"))
        })
        .transpose()?;
    let mut candidates = users
        .values()
        .filter(|user| user.authentication_methods.contains("password"))
        .filter_map(|user| Some((normalize_username(user.email.as_deref()?)?, user)))
        .filter(|(name, _)| {
            requested_user
                .as_ref()
                .is_none_or(|requested| name == requested)
        });
    // Legacy Cloud config omits the username and declares a single password user.
    let (username, user) = candidates
        .next()
        .filter(|_| candidates.next().is_none())
        .ok_or(ConfigError(
            "local login requires a single configured password user or AUTH_LOCAL_LOGIN_USERNAME",
        ))?;
    let value = required(env, LEGACY_HASH)?;
    let password_hash = validated_password_hash(&value).ok_or(UNSUPPORTED_HASH)?;
    Ok(Some(LocalLogin(BTreeMap::from([(
        username,
        LocalCredential {
            subject: user.canonical_subject.clone(),
            password_hash,
        },
    )]))))
}

fn validated_password_hash(value: &str) -> Option<String> {
    let (encoding, hash) = value.split_once('}').unwrap_or(("", value));
    if matches!(encoding, "" | "{bcrypt")
        && ["$2a$", "$2b$", "$2y$"]
            .iter()
            .any(|prefix| hash.starts_with(prefix))
    {
        let parts = hash.parse::<bcrypt::HashParts>().ok()?;
        return (4..=14)
            .contains(&parts.get_cost())
            .then(|| parts.format_for_version(bcrypt::Version::TwoB));
    }
    if !matches!(encoding, "" | "{argon2" | "{argon2@SpringSecurity_v5_8") || hash.len() > 256 {
        return None;
    }
    let mut parsed = argon2::PasswordHash::new(hash).ok()?;
    let params = argon2::Params::try_from(&parsed).ok()?;
    if parsed.algorithm.as_str() != "argon2id"
        || parsed.version != Some(19)
        || parsed.hash.is_none()
        || parsed
            .salt
            .is_none_or(|salt| salt.as_ref().len() < argon2::MIN_SALT_LEN)
        || parsed.params.iter().count() != 3
        || ["m", "t", "p"]
            .iter()
            .any(|key| parsed.params.get_decimal(*key).is_none())
        || params.m_cost() > 64 * 1024
        || params.t_cost() > 4
        || params.p_cost() > 4
    {
        return None;
    }
    parsed.params = (&params).try_into().ok()?;
    Some(parsed.to_string())
}

fn resolve_secret(
    env: &impl Fn(&str) -> Option<String>,
    value: String,
) -> Result<String, ConfigError> {
    let candidate = if let Some(template) = value.strip_prefix("${") {
        let name = template
            .strip_suffix('}')
            .ok_or(ConfigError("invalid client secret reference"))?;
        let (name, default) = name.split_once(':').unwrap_or((name, ""));
        if name.is_empty()
            || !name
                .bytes()
                .all(|c| c.is_ascii_uppercase() || c.is_ascii_digit() || c == b'_')
        {
            return Err(ConfigError("invalid client secret reference"));
        }
        env(name).unwrap_or_else(|| default.to_owned())
    } else {
        value
    };
    if candidate.trim().is_empty() || candidate.contains("${") {
        return Err(ConfigError("missing or unresolved OAuth client secret"));
    }
    Ok(candidate)
}

fn validate_client(
    client: &mut Client,
    groups: &BTreeSet<String>,
    subjects: &BTreeSet<String>,
) -> Result<(), ConfigError> {
    let interactive = client.grant_types.contains("authorization_code");
    if client.authentication_methods.is_empty() {
        client
            .authentication_methods
            .insert("client_secret_basic".into());
    }
    let public = client.is_public();
    let refresh = client.grant_types.contains("refresh_token");
    let invalid_auth = if public {
        client.secret.is_some()
            || client.authentication_methods.len() != 1
            || !interactive
            || client.grant_types.contains("client_credentials")
            || !client.require_proof_key
    } else {
        client.secret.is_none() || refresh
    };
    if client.id.trim().is_empty()
        || invalid_auth
        || client.grant_types.is_empty()
        || !client.grant_types.iter().all(|grant| {
            matches!(
                grant.as_str(),
                "authorization_code" | "client_credentials" | "refresh_token"
            )
        })
        || refresh != client.scopes.contains("offline_access")
        || (refresh && !client.scopes.contains("openid"))
        || client.scopes.is_empty()
        || client
            .scopes
            .iter()
            .any(|scope| scope.trim().is_empty() || scope.chars().any(char::is_whitespace))
        || client
            .scope_descriptions
            .iter()
            .any(|(scope, description)| {
                !client.scopes.contains(scope) || description.trim().is_empty()
            })
        || !client.authentication_methods.iter().all(|method| {
            matches!(
                method.as_str(),
                "client_secret_basic" | "client_secret_post" | "none"
            )
        })
        || (interactive && client.redirect_uris.is_empty())
        || client.redirect_uris.iter().any(|uri| {
            uri.contains('*')
                || if public {
                    !native_redirect(uri)
                } else {
                    http_uri(uri).is_none()
                }
        })
        || client
            .access_token_ttl
            .as_deref()
            .is_some_and(|s| duration(s).is_none_or(|d| d.is_zero()))
        || !client.allowed_groups.is_subset(groups)
        || !client.allowed_subjects.is_subset(subjects)
        || client
            .required_authentication_method
            .as_deref()
            .is_some_and(|s| !auth_method(s))
        || (!interactive
            && (!client.allowed_groups.is_empty()
                || !client.allowed_subjects.is_empty()
                || client.required_authentication_method.is_some()))
    {
        return Err(ConfigError(
            "invalid OAuth client registration or identity policy",
        ));
    }
    Ok(())
}

// A native redirect is an HTTPS App Link or a reverse-domain private
// scheme with an absolute path. Matching uses the exact registration.
fn native_redirect(uri: &str) -> bool {
    use openidconnect::url::Url;
    let Ok(url) = Url::parse(uri) else {
        return false;
    };
    if url.fragment().is_some() || url.query().is_some() || url.as_str() != uri {
        return false;
    }
    if url.scheme() == "https" {
        return url.host().is_some() && url.username().is_empty() && url.password().is_none();
    }
    url.scheme().contains('.')
        && url.host().is_none()
        && !url.cannot_be_a_base()
        && url.path().starts_with('/')
        && !url.path().starts_with("//")
        && url.path().len() > 1
}

fn entries(values: &[&str]) -> BTreeSet<String> {
    values.iter().map(|s| (*s).to_owned()).collect()
}

fn grafana_client(
    env: &impl Fn(&str) -> Option<String>,
    machine: bool,
) -> Result<Client, ConfigError> {
    let (id, secret, audience, redirect_uris, scopes, grant_types, allowed_groups) = if machine {
        (
            value(env, "GRAFANA_API_CLIENT_ID", "grafana-api"),
            required(env, "GRAFANA_API_CLIENT_SECRET")?,
            value(env, "GRAFANA_API_AUDIENCE", "grafana"),
            BTreeSet::new(),
            entries(&["grafana.api"]),
            entries(&["client_credentials"]),
            BTreeSet::new(),
        )
    } else {
        (
            value(env, "GRAFANA_OIDC_CLIENT_ID", "grafana"),
            required(env, "GRAFANA_OIDC_CLIENT_SECRET")?,
            value(env, "GRAFANA_OIDC_AUDIENCE", "grafana"),
            BTreeSet::from([value(
                env,
                "GRAFANA_OIDC_REDIRECT_URI",
                "https://grafana.calcifer.tech/login/generic_oauth",
            )]),
            entries(&["openid", "profile", "email"]),
            entries(&["authorization_code"]),
            entries(&["admin"]),
        )
    };
    if audience.trim().is_empty() {
        return Err(ConfigError("missing Grafana audience"));
    }
    Ok(Client {
        id,
        secret: Some(secret),
        redirect_uris,
        scopes,
        scope_descriptions: BTreeMap::new(),
        grant_types,
        audience: Some(audience),
        allowed_groups,
        authentication_methods: entries(&["client_secret_basic"]),
        require_proof_key: !machine,
        access_token_ttl: None,
        allowed_subjects: BTreeSet::new(),
        required_authentication_method: None,
    })
}

fn duration(input: &str) -> Option<Duration> {
    let (number, unit) = input.split_at(input.bytes().take_while(|c| c.is_ascii_digit()).count());
    let amount = number.parse::<u64>().ok()?;
    let seconds = match unit {
        "" | "ms" => return Some(Duration::from_millis(amount)),
        "s" => 1,
        "m" => 60,
        "h" => 3600,
        "d" => 86400,
        _ => return None,
    };
    Some(Duration::from_secs(amount.checked_mul(seconds)?))
}

fn load_state(env: &impl Fn(&str) -> Option<String>) -> Result<StateConfig, ConfigError> {
    let enabled = flag(env, "AUTH_STATE_ENABLED")?;
    let role = match value(env, "AUTH_STATE_ROLE", "CLOUD").as_str() {
        "CLOUD" => Role::Cloud,
        "HOME" => Role::Home,
        _ => return Err(ConfigError("invalid AUTH_STATE_ROLE")),
    };
    let redis = if enabled {
        let namespace = value(env, "AUTH_STATE_REDIS_NAMESPACE", "auth-rust");
        if namespace.is_empty()
            || namespace == "auth"
            || !namespace
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
        {
            return Err(ConfigError(
                "Rust requires a valid Redis namespace separate from Java",
            ));
        }
        let port = value(env, "AUTH_STATE_REDIS_PORT", "6379")
            .parse::<u16>()
            .ok()
            .filter(|p| *p != 0)
            .ok_or(ConfigError("invalid AUTH_STATE_REDIS_PORT"))?;
        Some(RedisConfig {
            host: {
                let host = value(env, "AUTH_STATE_REDIS_HOST", "localhost");
                if host.trim().is_empty() {
                    return Err(ConfigError("invalid AUTH_STATE_REDIS_HOST"));
                }
                host
            },
            port,
            username: required(env, "AUTH_STATE_REDIS_USERNAME")?,
            password: required(env, "AUTH_STATE_REDIS_PASSWORD")?,
            namespace,
        })
    } else {
        None
    };
    let read_duration = |key: &'static str, default: &str| {
        duration(&value(env, key, default)).ok_or(ConfigError(key))
    };
    let failure_threshold = value(env, "AUTH_STATE_FAILURE_THRESHOLD", "3")
        .parse()
        .ok()
        .filter(|n| *n > 0)
        .ok_or(ConfigError("invalid AUTH_STATE_FAILURE_THRESHOLD"))?;
    let cleanup_batch_size = value(env, "AUTH_STATE_CLEANUP_BATCH_SIZE", "100")
        .parse()
        .ok()
        .filter(|n| (1..=100).contains(n))
        .ok_or(ConfigError("invalid AUTH_STATE_CLEANUP_BATCH_SIZE"))?;
    let state = StateConfig {
        role,
        redis,
        failure_threshold,
        cleanup_batch_size,
        probe_interval: read_duration("AUTH_STATE_PROBE", "2s")?,
        minimum_isolation: read_duration("AUTH_STATE_MINIMUM_ISOLATION", "15s")?,
        stable_success: read_duration("AUTH_STATE_STABLE_SUCCESS", "30s")?,
        lease_ttl: read_duration("AUTH_STATE_LEASE_TTL", "30s")?,
        gate_ttl: read_duration("AUTH_STATE_GATE_TTL", "20s")?,
        drain: read_duration("AUTH_STATE_DRAIN", "3s")?,
        access_token_ttl: read_duration("AUTH_STATE_ACCESS_TOKEN_TTL", "5m")?,
        refresh_idle_ttl: read_duration("AUTH_STATE_REFRESH_IDLE_TTL", "168h")?,
        refresh_absolute_ttl: read_duration("AUTH_STATE_REFRESH_ABSOLUTE_TTL", "720h")?,
    };
    if state.refresh_idle_ttl.is_zero()
        || state.refresh_idle_ttl > state.refresh_absolute_ttl
        || state.refresh_absolute_ttl > Duration::from_secs(90 * 24 * 60 * 60)
    {
        return Err(ConfigError("invalid refresh session timings"));
    }
    if [
        state.probe_interval,
        state.minimum_isolation,
        state.stable_success,
        state.access_token_ttl,
    ]
    .iter()
    .any(Duration::is_zero)
        || state.gate_ttl <= state.drain
        || state.lease_ttl <= state.drain
    {
        return Err(ConfigError("invalid authorization state recovery timings"));
    }
    Ok(state)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub(crate) const CATALOG: &str = r#"
identity:
  groups: [admin, guest]
  users:
    owner:
      email: owner@example.test
      canonical-subject: user:owner
      groups: [admin]
      authentication-methods: [password, google]
  clients:
    app:
      id: app
      secret: ${APP_CLIENT_SECRET}
      redirect-uris: [https://app.example.test/callback]
      scopes: [openid, email]
      grant-types: [authorization_code]
      authentication-methods: [client_secret_post]
      audience: app-resource
      require-proof-key: true
      access-token-ttl: 10m
      allowed-subjects: [user:owner]
"#;

    fn load(
        catalog: &str,
        key: io::Result<Vec<u8>>,
        overrides: &[(&str, &str)],
    ) -> Result<Config, ConfigError> {
        let mut env = BTreeMap::from([
            ("AUTH_ISSUER", "https://auth.example.test"),
            ("GOOGLE_CLIENT_ID", "example-client"),
            ("GOOGLE_CLIENT_SECRET", "fixture-google"),
            ("GRAFANA_OIDC_CLIENT_SECRET", "fixture-grafana"),
            ("GRAFANA_API_CLIENT_SECRET", "fixture-machine"),
            ("APP_CLIENT_SECRET", "fixture-app"),
        ]);
        env.extend(overrides.iter().copied());
        Config::load_with(
            |name| env.get(name).map(|v| (*v).to_owned()),
            |path| match path.to_str() {
                Some(CATALOG_PATH) => Ok(catalog.as_bytes().to_vec()),
                Some(
                    "/var/run/secrets/authorization-server/jwt-private-key.pem" | "/fixture.pem",
                ) => key
                    .as_ref()
                    .map(Clone::clone)
                    .map_err(|e| io::Error::from(e.kind())),
                _ => Err(io::Error::from(io::ErrorKind::NotFound)),
            },
        )
    }

    pub(crate) fn fixture(catalog: &str, env: &[(&str, &str)]) -> Result<Config, ConfigError> {
        load(catalog, Ok(crate::keys::fixture_pem().to_vec()), env)
    }

    #[test]
    fn reads_catalog_and_combines_legacy_clients() {
        let config = fixture(
            CATALOG,
            &[("AUTH_SIGNING_KEY_LOCATION", "file:/fixture.pem")],
        )
        .unwrap();
        assert_eq!(config.issuer, "https://auth.example.test");
        assert_eq!(config.users["owner"].canonical_subject, "user:owner");
        assert_eq!(config.clients.len(), 3);
        let app = &config.clients["app"];
        assert_eq!(app.secret.as_deref(), Some("fixture-app"));
        assert!(app.require_proof_key);
        assert!(app.authentication_methods.contains("client_secret_post"));
        assert!(config.clients["grafana"].allowed_groups.contains("admin"));
        assert!(config.clients["grafana-api"].scopes.contains("grafana.api"));
        assert!(config.state.redis.is_none());
        assert!(config.local_login.is_none());
    }

    #[test]
    fn scope_descriptions_are_optional_and_only_describe_registered_scopes() {
        let without_descriptions = fixture(CATALOG, &[]).unwrap();
        assert!(
            without_descriptions.clients["app"]
                .scope_descriptions
                .is_empty()
        );
        let catalog = CATALOG.replace(
            "      scopes: [openid, email]",
            "      scopes: [openid, email]\n      scope-descriptions:\n        openid: Identify your account.",
        );
        let config = fixture(&catalog, &[]).unwrap();
        assert_eq!(
            config.clients["app"].scope_descriptions["openid"],
            "Identify your account."
        );
        let unknown_scope = catalog.replace("openid: Identify", "profile: Identify");
        assert!(fixture(&unknown_scope, &[]).is_err());
        assert!(fixture(&catalog.replace("Identify your account.", "'  '"), &[]).is_err());
    }

    #[test]
    fn public_native_registration_requires_explicit_refresh_and_offline_scope() {
        let native = r#"
    native:
      id: fixture-native
      redirect-uris: [test.example.native:/oauth2/callback, https://native.example.test/oauth2/callback]
      scopes: [openid, sample.read]
      audience: fixture-native-resource
      grant-types: [authorization_code]
      authentication-methods: [none]
      require-proof-key: true
      allowed-groups: [guest]
"#;
        let config = fixture(&format!("{CATALOG}{native}"), &[]).unwrap();
        assert!(config.clients["fixture-native"].is_public());
        assert!(!config.clients["fixture-native"].enables_refresh());
        let enabled = native
            .replace(
                "[authorization_code]",
                "[authorization_code, refresh_token]",
            )
            .replace(
                "[openid, sample.read]",
                "[openid, sample.read, offline_access]",
            );
        let config = fixture(&format!("{CATALOG}{enabled}"), &[]).unwrap();
        assert!(config.clients["fixture-native"].enables_refresh());
        assert!(
            fixture(
                &format!("{CATALOG}{}", enabled.replace("openid, ", "")),
                &[]
            )
            .is_err()
        );
        assert!(
            fixture(
                &format!("{CATALOG}{}", enabled.replace(", refresh_token", "")),
                &[]
            )
            .is_err()
        );
        assert!(
            fixture(
                &format!("{CATALOG}{}", enabled.replace(", offline_access", "")),
                &[]
            )
            .is_err()
        );
        let confidential = CATALOG
            .replace(
                "[authorization_code]",
                "[authorization_code, refresh_token]",
            )
            .replace("[openid, email]", "[openid, email, offline_access]");
        assert!(fixture(&confidential, &[]).is_err());
        for (original, replacement) in [
            (
                "id: fixture-native",
                "id: fixture-native\n      secret: unused",
            ),
            ("[none]", "[none, client_secret_post]"),
            ("[none]", "[client_secret_basic]"),
            (
                "[authorization_code]",
                "[authorization_code, client_credentials]",
            ),
            ("[authorization_code]", "[refresh_token]"),
            ("require-proof-key: true", "require-proof-key: false"),
            (
                "[test.example.native:/oauth2/callback, https://native.example.test/oauth2/callback]",
                "[]",
            ),
            ("test.example.native:/oauth2/callback", "relative/callback"),
            (
                "test.example.native:/oauth2/callback",
                "test.example.native:/oauth2/*",
            ),
        ] {
            assert!(
                fixture(
                    &format!("{CATALOG}{}", native.replace(original, replacement)),
                    &[]
                )
                .is_err()
            );
        }
    }

    #[test]
    fn refresh_lifetimes_are_configurable_and_bounded() {
        let load = |idle, absolute| {
            fixture(
                CATALOG,
                &[
                    ("AUTH_STATE_REFRESH_IDLE_TTL", idle),
                    ("AUTH_STATE_REFRESH_ABSOLUTE_TTL", absolute),
                ],
            )
        };
        let state = load("1h", "1d").unwrap().state;
        assert_eq!(state.refresh_idle_ttl, Duration::from_secs(3_600));
        assert_eq!(state.refresh_absolute_ttl, Duration::from_secs(86_400));
        assert!(load("0s", "1d").is_err());
        assert!(load("2d", "1d").is_err());
        assert!(load("1h", "100d").is_err());
    }

    #[test]
    fn enabled_home_requires_isolated_redis_namespace_and_valid_timings() {
        let mut env = [
            ("AUTH_STATE_ENABLED", "true"),
            ("AUTH_STATE_ROLE", "HOME"),
            ("AUTH_STATE_REDIS_USERNAME", "user"),
            ("AUTH_STATE_REDIS_PASSWORD", "fixture-redis"),
            ("AUTH_STATE_REDIS_NAMESPACE", "auth-rust-tests"),
            ("AUTH_STATE_GATE_TTL", "4s"),
        ];
        let config = fixture(CATALOG, &env).unwrap();
        assert_eq!(config.state.role, Role::Home);
        assert_eq!(config.state.redis.unwrap().namespace, "auth-rust-tests");
        env[4].1 = "auth";
        assert!(fixture(CATALOG, &env).is_err());
        env[4].1 = "auth-rust-tests";
        env[5].1 = "3s";
        assert!(fixture(CATALOG, &env).is_err());
        env[5].1 = "4s";
        env[3].1 = "";
        assert!(fixture(CATALOG, &env).is_err());
    }

    #[test]
    fn rejects_ambiguous_clients_subject_policy_and_blank_secret() {
        let collision = CATALOG.replace("id: app", "id: grafana");
        assert!(fixture(&collision, &[]).is_err());
        let unknown_subject = CATALOG.replace(
            "allowed-subjects: [user:owner]",
            "allowed-subjects: [user:unknown]",
        );
        assert!(fixture(&unknown_subject, &[]).is_err());
        assert!(fixture(CATALOG, &[("APP_CLIENT_SECRET", "")]).is_err());
    }

    #[test]
    fn password_fallback_requires_catalog_user_and_supported_hash_encoding() {
        let bcrypt = format!(
            "{{bcrypt}}{}",
            bcrypt::hash("dummy input", 4)
                .unwrap()
                .replacen("$2b$", "$2y$", 1)
        );
        let argon = format!(
            "{{argon2@SpringSecurity_v5_8}}{}",
            fixture_argon_hash(b"dummy input")
        );
        for hash in [&bcrypt, &argon] {
            let env = [
                ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
                ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", hash),
            ];
            assert_eq!(
                fixture(CATALOG, &env)
                    .unwrap()
                    .local_login
                    .unwrap()
                    .credential("OWNER@example.test")
                    .unwrap()
                    .subject,
                "user:owner"
            );
            let google_only = CATALOG.replace("[password, google]", "[google]");
            assert!(fixture(&google_only, &env).is_err());
        }
        assert!(
            fixture(
                CATALOG,
                &[
                    ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
                    ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", "invalid-hash")
                ]
            )
            .is_err()
        );
    }

    pub(crate) fn fixture_argon_hash(password: &[u8]) -> String {
        use argon2::PasswordHasher;
        let mut salt = [0; 16];
        getrandom::fill(&mut salt).unwrap();
        let params = argon2::Params::new(512, 2, 1, None).unwrap();
        argon2::Argon2::from(params)
            .hash_password_with_salt(password, &salt)
            .unwrap()
            .to_string()
    }

    fn multi_catalog() -> String {
        CATALOG.replace(
            "  clients:",
            r#"      local-username: Owner
      password-hash-env: OWNER_HASH
    guest:
      canonical-subject: user:guest
      groups: [guest]
      authentication-methods: [password]
      local-username: Guest
      password-hash-env: GUEST_HASH
    viewer:
      email: viewer@example.test
      canonical-subject: user:viewer
      groups: [guest]
      authentication-methods: [google]
  clients:"#,
        )
    }

    #[test]
    fn per_user_identity_preserves_subject_and_groups_and_rejects_ambiguity() {
        let catalog = multi_catalog();
        let owner_hash = bcrypt::hash("dummy owner input", 4).unwrap();
        let guest_hash = fixture_argon_hash(b"dummy guest input");
        let env = [
            ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
            ("OWNER_HASH", &owner_hash),
            ("GUEST_HASH", &guest_hash),
        ];
        let config = fixture(&catalog, &env).unwrap();
        assert!(config.users["guest"].email.is_none());
        assert_eq!(config.users["guest"].groups, entries(&["guest"]));
        let local = config.local_login.unwrap();
        assert_eq!(local.credential("gUeST").unwrap().subject, "user:guest");
        assert_eq!(local.credential("OWNER").unwrap().subject, "user:owner");
        assert!(local.credential("viewer@example.test").is_none());
        assert!(local.credential(" Guest").is_none());
        let duplicate_user_key = catalog.replace("    viewer:", "    guest:");
        assert_eq!(
            fixture(&duplicate_user_key, &env).err(),
            Some(ConfigError("invalid identity catalog YAML"))
        );
        for (from, to) in [
            ("groups: [guest]", "groups: [missing]"),
            ("user:guest", "user:owner"),
            ("local-username: Guest", "local-username: oWnEr"),
            ("local-username: Guest", "local-username: üser"),
            ("viewer@example.test", "OWNER@example.test"),
            ("email: viewer@example.test", "# missing Google email"),
            (
                "authentication-methods: [google]",
                "authentication-methods: [external]",
            ),
            (
                "authentication-methods: [google]",
                "authentication-methods: [google]\n      local-username: viewer",
            ),
        ] {
            assert!(
                fixture(&catalog.replace(from, to), &env).is_err(),
                "accepted invalid catalog: {from}"
            );
        }
    }

    #[test]
    fn per_user_bindings_fail_closed_and_global_switch_disables_login() {
        let catalog = multi_catalog();
        let owner_hash = bcrypt::hash("dummy owner input", 4).unwrap();
        let guest_hash = fixture_argon_hash(b"dummy guest input");
        let mut env = vec![
            ("AUTH_LOCAL_LOGIN_ENABLED", "false"),
            ("OWNER_HASH", owner_hash.as_str()),
            ("GUEST_HASH", guest_hash.as_str()),
        ];
        assert!(fixture(&catalog, &env).unwrap().local_login.is_none());
        assert!(fixture(&catalog, &env[..2]).is_err());
        for (name, value) in [(LEGACY_USERNAME, ""), (LEGACY_HASH, &owner_hash)] {
            env.push((name, value));
            assert_eq!(
                fixture(&catalog, &env).err(),
                Some(ConfigError(
                    "cannot mix legacy and per-user local password configuration"
                ))
            );
            env.pop();
        }
        env[0].1 = "true";
        assert!(fixture(&catalog.replace("GUEST_HASH", "OWNER_HASH"), &env).is_err());
        assert!(
            fixture(
                &catalog.replace("password-hash-env: GUEST_HASH", "# missing binding"),
                &env
            )
            .is_err()
        );
        let excessive_argon = guest_hash.replace("m=512", "m=131072");
        let excessive_bcrypt = owner_hash.replacen("$04$", "$31$", 1);
        for invalid in [
            "",
            "not-a-hash",
            &owner_hash,
            &excessive_argon,
            &excessive_bcrypt,
        ] {
            env[2].1 = invalid;
            assert!(fixture(&catalog, &env).is_err());
        }
    }

    #[test]
    fn diagnostics_do_not_include_yaml_values_key_paths_or_password_data() {
        let invalid = CATALOG.replace("[openid, email]", "synthetic-sensitive-value");
        let yaml_error = fixture(&invalid, &[]).err().unwrap();
        assert_eq!(yaml_error.to_string(), "invalid identity catalog YAML");
        let key_error = load(CATALOG, Err(io::Error::other("sensitive key path")), &[])
            .err()
            .unwrap();
        assert_eq!(key_error.to_string(), "cannot read mounted signing key");
        let invalid_key = load(CATALOG, Ok(b" \n".to_vec()), &[]).err().unwrap();
        assert_eq!(
            invalid_key.to_string(),
            "mounted signing key must be a usable RSA private key"
        );
        let hash_error = fixture(
            CATALOG,
            &[
                ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
                ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", "bad-sensitive-hash"),
            ],
        )
        .err()
        .unwrap();
        assert_eq!(hash_error, UNSUPPORTED_HASH);
        let per_user_error = fixture(
            &multi_catalog().replace("OWNER_HASH", "SYNTHETIC_PRIVATE_IDENTIFIER"),
            &[],
        )
        .err()
        .unwrap();
        assert_eq!(
            per_user_error.to_string(),
            "missing per-user local password hash"
        );
    }
}
