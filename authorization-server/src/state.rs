//! Route-scoped storage for short-lived authorization records.

use crate::{
    browser_sessions::random,
    config::{Role, StateConfig},
};
use axum::{
    Json,
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use redis::{
    Client, IntoConnectionInfo, RedisConnectionInfo, RedisError, aio::MultiplexedConnection,
};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

mod recovery;
mod telemetry;
use recovery::{Attempt, Control, Isolation, RecoveryConfig};
use telemetry::{HttpMetrics, Phase, Telemetry};

const IO_TIMEOUT: Duration = Duration::from_secs(2);
const LOCAL_LIMIT: usize = 12_288;
const MAX_RECORD: usize = 32 * 1024;
const INIT: &str = "
local generation = redis.call('GET', KEYS[1])
if not generation then
    redis.call('SET', KEYS[1], '1')
    generation = '1'
end
return {generation, redis.call('GET', KEYS[2]), redis.call('GET', KEYS[3]), redis.call('GET', KEYS[4])}";
const READ: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return redis.error_reply('STALE_ROUTE') end
return redis.call('GET', KEYS[2])";
// Check the generation and snapshot in the same command as the write. Only an explicit
// comparison failure is retryable, never transport errors or timeouts.
const MUTATE: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return redis.error_reply('STALE_ROUTE') end
if (redis.call('GET', KEYS[2]) or '') ~= ARGV[2] then return 0 end
if ARGV[3] ~= '' then
    if KEYS[2] ~= KEYS[3] and redis.call('EXISTS', KEYS[3]) ~= 0 then
        return redis.error_reply('STATE_COLLISION')
    end
    redis.call('SET', KEYS[3], ARGV[3], 'PX', ARGV[4])
end
if ARGV[3] == '' or KEYS[2] ~= KEYS[3] then redis.call('DEL', KEYS[2]) end
return 1";

const CREATE_REFRESH: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return redis.error_reply('STALE_ROUTE') end
if redis.call('SET', KEYS[2], ARGV[2], 'PXAT', ARGV[3], 'NX') then return 1 end
return 0";
// A retained successor is also the spent marker for its predecessor. All
// entries expire at the family's absolute deadline; the verifier and idle
// deadline are checked before inserting a successor or revoking the family.
// Each path writes at most once (a Redis script error does not roll back writes).
const ROTATE_REFRESH: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return redis.error_reply('STALE_ROUTE') end
if redis.call('GET', KEYS[2]) ~= ARGV[2] then return 0 end
local current = ARGV[3]
if KEYS[2] ~= KEYS[3] then current = redis.call('GET', KEYS[3]) end
if not current or #current <= 43 then return 0 end
local difference = 0
for i = 1, 43 do
    difference = bit.bor(difference, bit.bxor(string.byte(current, i), string.byte(ARGV[4], i)))
end
if difference ~= 0 then return 0 end
if redis.call('EXISTS', KEYS[4]) ~= 0 then
    redis.call('DEL', KEYS[2])
    return 0
end
if tonumber(string.sub(current, 44)) <= tonumber(ARGV[5]) then return 0 end
if ARGV[6] ~= '' then redis.call('SET', KEYS[4], ARGV[6], 'PXAT', ARGV[7]) end
return 1";

#[derive(Clone, Copy, Debug)]
pub(crate) struct Unavailable;

pub(crate) fn unavailable() -> Response {
    (
        StatusCode::SERVICE_UNAVAILABLE,
        [
            (header::RETRY_AFTER, "2"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        Json(serde_json::json!({"error":"temporarily_unavailable"})),
    )
        .into_response()
}

pub struct StateStore {
    backend: Store,
    requests: HttpMetrics,
}

enum Store {
    Local(Arc<LocalEpoch>),
    Redis(Arc<RedisState>),
}

struct RedisState {
    namespace: String,
    client: Client,
    availability: Availability,
    probe_interval: Duration,
    recovery: RecoveryConfig,
}

struct Availability {
    role: Role,
    failure_threshold: u32,
    mode: Mutex<Mode>,
    telemetry: Telemetry,
}

enum Mode {
    Connected {
        failures: u32,
    },
    Isolated(Isolation),
    Recovering {
        isolation: Isolation,
        attempt: Attempt,
    },
}

type LocalRecords = HashMap<String, (Instant, Vec<u8>)>;

struct LocalEpoch {
    prefix: String,
    records: Mutex<Option<LocalRecords>>,
}

pub(crate) struct Route {
    prefix: String,
    backend: Backend,
}

enum Backend {
    Local {
        epoch: Arc<LocalEpoch>,
        isolated: bool,
    },
    Redis {
        state: Arc<RedisState>,
        generation: String,
        connection: MultiplexedConnection,
    },
}

#[derive(Clone, Copy)]
pub(crate) enum Kind {
    Session,
    Code,
    Access,
    Refresh,
}

impl Kind {
    fn name(self) -> &'static str {
        match self {
            Self::Session => "session",
            Self::Code => "code",
            Self::Access => "access",
            Self::Refresh => "refresh",
        }
    }
}

pub(crate) struct Record<T> {
    pub(crate) value: T,
    encoded: Vec<u8>,
}

#[derive(Serialize, Deserialize)]
pub(crate) struct RefreshFamily<T> {
    absolute_until: u64,
    initial: String,
    pub(crate) grant: T,
}

#[derive(Serialize, Deserialize)]
struct Envelope<T> {
    version: u8,
    data: T,
}

impl StateStore {
    pub fn new(config: &StateConfig) -> Result<Self, &'static str> {
        let backend = if let Some(redis) = &config.redis {
            if redis.namespace.is_empty()
                || redis.namespace == "auth"
                || !redis
                    .namespace
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            {
                return Err("invalid Rust Redis namespace");
            }
            let credentials = RedisConnectionInfo::default()
                .set_skip_set_lib_name()
                .set_username(&redis.username)
                .set_password(&redis.password);
            let info = (redis.host.as_str(), redis.port)
                .into_connection_info()
                .map_err(|_| "invalid Redis connection settings")?
                .set_redis_settings(credentials);
            Store::Redis(Arc::new(RedisState {
                namespace: redis.namespace.clone(),
                client: Client::open(info).map_err(|_| "invalid Redis connection settings")?,
                availability: Availability::new(config.role, config.failure_threshold),
                probe_interval: config.probe_interval,
                recovery: RecoveryConfig::new(config)?,
            }))
        } else {
            return Self::local();
        };
        Ok(Self {
            backend,
            requests: HttpMetrics::default(),
        })
    }

    pub(crate) fn local() -> Result<Self, &'static str> {
        let epoch = LocalEpoch::fresh().map_err(|_| "could not create local state epoch")?;
        Ok(Self {
            backend: Store::Local(epoch),
            requests: HttpMetrics::default(),
        })
    }

    pub fn start_probes(&self) -> Option<tokio::task::JoinHandle<()>> {
        let Store::Redis(redis) = &self.backend else {
            return None;
        };
        let redis = Arc::clone(redis);
        Some(tokio::spawn(async move {
            run_probes(redis.probe_interval, move || {
                let redis = Arc::clone(&redis);
                async move { redis.probe().await }
            })
            .await;
        }))
    }

    pub(crate) async fn route(&self) -> Result<Route, Unavailable> {
        match &self.backend {
            Store::Local(epoch) => Ok(epoch.route(false)),
            Store::Redis(redis) => match redis.availability.isolation()? {
                Some(epoch) => Ok(epoch.route(true)),
                None => redis.connected_route().await,
            },
        }
    }
}

impl LocalEpoch {
    fn fresh() -> Result<Arc<Self>, Unavailable> {
        Ok(Arc::new(Self {
            prefix: format!("l.{}.", random()?),
            records: Mutex::new(Some(HashMap::new())),
        }))
    }

    fn route(self: &Arc<Self>, isolated: bool) -> Route {
        Route {
            prefix: self.prefix.clone(),
            backend: Backend::Local {
                epoch: Arc::clone(self),
                isolated,
            },
        }
    }
}

impl Availability {
    fn new(role: Role, failure_threshold: u32) -> Self {
        Self {
            role,
            failure_threshold,
            mode: Mutex::new(Mode::Connected { failures: 0 }),
            telemetry: Telemetry::new(role),
        }
    }

    fn isolation(&self) -> Result<Option<Arc<LocalEpoch>>, Unavailable> {
        match &*self.mode.lock().map_err(|_| Unavailable)? {
            Mode::Connected { .. } => Ok(None),
            Mode::Isolated(isolation) => Ok(Some(Arc::clone(&isolation.epoch))),
            Mode::Recovering { .. } => Err(Unavailable),
        }
    }

    fn admit_connected(&self, observed: Option<&Control>) -> Result<(), Unavailable> {
        let mut mode = self.mode.lock().map_err(|_| Unavailable)?;
        let Mode::Connected { failures } = &mut *mode else {
            return Err(Unavailable);
        };
        *failures = 0;
        if let Some(observed) = observed {
            self.telemetry.control_observed(observed.generation);
            self.telemetry.phase(if observed.gate.is_some() {
                Phase::Recovering
            } else {
                Phase::Connected
            });
        }
        Ok(())
    }

    fn record_transport_failure(&self) -> Result<(), Unavailable> {
        self.telemetry.unavailable(true);
        if self.role == Role::Home {
            let mut mode = self.mode.lock().map_err(|_| Unavailable)?;
            if let Mode::Connected { failures } = &mut *mode {
                *failures = failures.saturating_add(1);
                if *failures >= self.failure_threshold {
                    *mode = Mode::Isolated(Isolation::new(LocalEpoch::fresh()?));
                    self.telemetry.phase(Phase::Isolated);
                }
            }
        }
        Ok(())
    }
}

async fn run_probes<F: Future<Output = ()>>(interval: Duration, mut probe: impl FnMut() -> F) {
    loop {
        tokio::time::sleep(interval).await;
        probe().await;
    }
}

impl RedisState {
    async fn connected_route(self: &Arc<Self>) -> Result<Route, Unavailable> {
        let (connection, observed) = self
            .read_control()
            .await
            .inspect_err(|_| self.availability.telemetry.unavailable(false))?;
        // An established recovery gate is not a Redis outage. Reset failure hysteresis
        // but refuse the request. A late Redis reply may not undo a local transition.
        self.availability.admit_connected(Some(&observed))?;
        if observed.gate.is_some() {
            return Err(Unavailable);
        }
        let generation = observed.generation.to_string();
        Ok(Route {
            prefix: format!("r.{generation}."),
            backend: Backend::Redis {
                state: Arc::clone(self),
                generation,
                connection,
            },
        })
    }

    async fn observe_transport<T>(
        &self,
        operation: impl Future<Output = Result<T, RedisError>>,
    ) -> Result<T, Unavailable> {
        match tokio::time::timeout(IO_TIMEOUT, operation).await {
            Ok(Ok(value)) => Ok(value),
            Ok(Err(error)) if !error.is_io_error() && !error.is_timeout() => Err(Unavailable),
            _ => {
                self.availability.record_transport_failure()?;
                // The operation might have committed; never call route() again or retry here.
                Err(Unavailable)
            }
        }
    }

    async fn query<T: redis::FromRedisValue>(
        &self,
        connection: &mut MultiplexedConnection,
        command: &redis::Cmd,
    ) -> Result<T, Unavailable> {
        self.observe_transport(command.query_async(connection))
            .await
    }
}

impl Route {
    pub(crate) fn is_isolated(&self) -> bool {
        matches!(self.backend, Backend::Local { isolated: true, .. })
    }
    pub(crate) fn supports_refresh(&self) -> bool {
        matches!(self.backend, Backend::Redis { .. })
    }

    pub(crate) fn id(&self) -> Result<String, Unavailable> {
        Ok(format!("{}{}", self.prefix, random()?))
    }

    fn key(&self, kind: Kind, id: &str) -> Option<String> {
        let suffix = id.strip_prefix(&self.prefix)?;
        if !valid_random(suffix) {
            return None;
        }
        Some(match &self.backend {
            Backend::Local { .. } => format!("{}:{id}", kind.name()),
            Backend::Redis {
                state, generation, ..
            } => format!("{}:g:{generation}:{}:{id}", state.namespace, kind.name()),
        })
    }

    pub(crate) async fn get<T: DeserializeOwned>(
        &self,
        kind: Kind,
        id: &str,
    ) -> Result<Option<Record<T>>, Unavailable> {
        let Some(key) = self.key(kind, id) else {
            return Ok(None);
        };
        let encoded: Option<Vec<u8>> = match &self.backend {
            Backend::Local { epoch, .. } => {
                let records = epoch.records.lock().map_err(|_| Unavailable)?;
                live(records.as_ref().ok_or(Unavailable)?, &key, Instant::now()).map(<[u8]>::to_vec)
            }
            Backend::Redis {
                state,
                generation,
                connection,
            } => {
                let mut command = redis::cmd("EVAL");
                command
                    .arg(READ)
                    .arg(2)
                    .arg(control(&state.namespace, "generation"))
                    .arg(key)
                    .arg(generation);
                state.query(&mut connection.clone(), &command).await?
            }
        };
        encoded
            .map(|encoded| {
                if encoded.len() > MAX_RECORD {
                    return Err(Unavailable);
                }
                let Envelope { version, data } =
                    serde_json::from_slice(&encoded).map_err(|_| Unavailable)?;
                if version != 1 {
                    return Err(Unavailable);
                }
                Ok(Record {
                    value: data,
                    encoded,
                })
            })
            .transpose()
    }

    pub(crate) async fn replace<T: Serialize>(
        &self,
        kind: Kind,
        id: &str,
        old: Option<&Record<T>>,
        new: Option<(&str, &T, Duration)>,
    ) -> Result<bool, Unavailable> {
        let key = self.key(kind, id).ok_or(Unavailable)?;
        let expected = old.map(|record| record.encoded.as_slice());
        let (target, encoded, millis) = if let Some((new_id, data, ttl)) = new {
            let target = self.key(kind, new_id).ok_or(Unavailable)?;
            let encoded =
                serde_json::to_vec(&Envelope { version: 1, data }).map_err(|_| Unavailable)?;
            let millis = u64::try_from(ttl.as_millis()).map_err(|_| Unavailable)?;
            if millis == 0 || encoded.len() > MAX_RECORD {
                return Err(Unavailable);
            }
            (target, encoded, millis)
        } else {
            (key.clone(), Vec::new(), 0)
        };
        match &self.backend {
            Backend::Local { epoch, .. } => {
                let mut epoch_records = epoch.records.lock().map_err(|_| Unavailable)?;
                let records = epoch_records.as_mut().ok_or(Unavailable)?;
                let now = Instant::now();
                if live(records, &key, now) != expected {
                    return Ok(false);
                }
                if millis != 0 {
                    if key != target && live(records, &target, now).is_some() {
                        return Err(Unavailable);
                    }
                    if expected.is_none() && records.len() >= LOCAL_LIMIT {
                        records.retain(|_, (deadline, _)| *deadline > now);
                        if records.len() >= LOCAL_LIMIT {
                            return Err(Unavailable);
                        }
                    }
                    let deadline = now
                        .checked_add(Duration::from_millis(millis))
                        .ok_or(Unavailable)?;
                    records.insert(target.clone(), (deadline, encoded));
                }
                if key != target || millis == 0 {
                    records.remove(&key);
                }
                Ok(true)
            }
            Backend::Redis {
                state,
                generation,
                connection,
            } => {
                let mut command = redis::cmd("EVAL");
                command
                    .arg(MUTATE)
                    .arg(3)
                    .arg(control(&state.namespace, "generation"))
                    .arg(key)
                    .arg(target)
                    .arg(generation)
                    .arg(expected.unwrap_or_default())
                    .arg(encoded)
                    .arg(millis);
                state.query(&mut connection.clone(), &command).await
            }
        }
    }

    pub(crate) async fn create_refresh<T: Serialize>(
        &self,
        id: &str,
        grant: &T,
        verifier: &str,
        idle_ttl: Duration,
        absolute_ttl: Duration,
    ) -> Result<(), Unavailable> {
        let Backend::Redis {
            state,
            generation,
            connection,
        } = &self.backend
        else {
            return Err(Unavailable);
        };
        let key = self.key(Kind::Refresh, id).ok_or(Unavailable)?;
        let now = epoch_millis()?;
        let absolute_until = deadline(now, absolute_ttl)?;
        let idle_until = deadline(now, idle_ttl)?.min(absolute_until);
        let data = RefreshFamily {
            absolute_until,
            initial: format!("{verifier}{idle_until}"),
            grant,
        };
        let encoded =
            serde_json::to_vec(&Envelope { version: 1, data }).map_err(|_| Unavailable)?;
        if encoded.len() > MAX_RECORD {
            return Err(Unavailable);
        }
        let mut command = redis::cmd("EVAL");
        command
            .arg(CREATE_REFRESH)
            .arg(2)
            .arg(control(&state.namespace, "generation"))
            .arg(key)
            .arg(generation)
            .arg(encoded)
            .arg(absolute_until);
        state
            .query::<bool>(&mut connection.clone(), &command)
            .await?
            .then_some(())
            .ok_or(Unavailable)
    }

    pub(crate) async fn rotate_refresh<T>(
        &self,
        id: &str,
        index: u64,
        family: &Record<RefreshFamily<T>>,
        verifier: &str,
        next_verifier: Option<&str>,
        idle_ttl: Duration,
    ) -> Result<bool, Unavailable> {
        let Backend::Redis {
            state,
            generation,
            connection,
        } = &self.backend
        else {
            return Err(Unavailable);
        };
        let key = self.key(Kind::Refresh, id).ok_or(Unavailable)?;
        let Some(next_index) = index.checked_add(1) else {
            return Ok(false);
        };
        let now = epoch_millis()?;
        let absolute_until = family.value.absolute_until;
        if absolute_until <= now {
            return Ok(false);
        }
        let idle_until = deadline(now, idle_ttl)?.min(absolute_until);
        let current = if index == 0 {
            key.clone()
        } else {
            format!("{key}:{index}")
        };
        let next = format!("{key}:{next_index}");
        let mut command = redis::cmd("EVAL");
        command
            .arg(ROTATE_REFRESH)
            .arg(4)
            .arg(control(&state.namespace, "generation"))
            .arg(key)
            .arg(current)
            .arg(next)
            .arg(generation)
            .arg(&family.encoded)
            .arg(&family.value.initial)
            .arg(verifier)
            .arg(now)
            .arg(next_verifier.map_or_else(String::new, |proof| format!("{proof}{idle_until}")))
            .arg(absolute_until);
        state.query(&mut connection.clone(), &command).await
    }

    pub(crate) async fn create<T: Serialize>(
        &self,
        kind: Kind,
        id: &str,
        data: &T,
        ttl: Duration,
    ) -> Result<(), Unavailable> {
        self.replace(kind, id, None, Some((id, data, ttl)))
            .await?
            .then_some(())
            .ok_or(Unavailable)
    }
}

fn epoch_millis() -> Result<u64, Unavailable> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Unavailable)?
        .as_millis()
        .try_into()
        .map_err(|_| Unavailable)
}

fn deadline(now: u64, ttl: Duration) -> Result<u64, Unavailable> {
    now.checked_add(ttl.as_millis().try_into().map_err(|_| Unavailable)?)
        .ok_or(Unavailable)
}

fn live<'a>(records: &'a LocalRecords, key: &str, now: Instant) -> Option<&'a [u8]> {
    records
        .get(key)
        .filter(|(deadline, _)| *deadline > now)
        .map(|(_, value)| value.as_slice())
}

fn control(namespace: &str, name: &str) -> String {
    format!("{namespace}:control:{name}")
}

pub(crate) fn valid_random(value: &str) -> bool {
    value.len() == 43
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

pub(crate) fn valid_id(value: &str) -> bool {
    match value.split_once('.') {
        Some((owner, rest)) => rest.split_once('.').is_some_and(|(epoch, suffix)| {
            (match owner {
                "l" => valid_random(epoch),
                "r" => epoch
                    .parse::<u64>()
                    .is_ok_and(|n| n > 0 && n.to_string() == epoch),
                _ => false,
            }) && valid_random(suffix)
        }),
        None => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn background_probes_only_isolate_home_after_the_configured_threshold() {
        let home = Arc::new(Availability::new(Role::Home, 3));
        let cloud = Arc::new(Availability::new(Role::Cloud, 3));
        let (probed_home, probed_cloud) = (Arc::clone(&home), Arc::clone(&cloud));
        let interval = Duration::from_secs(5);
        let probes = tokio::spawn(async move {
            run_probes(interval, || {
                probed_home.record_transport_failure().unwrap();
                probed_cloud.record_transport_failure().unwrap();
                std::future::ready(())
            })
            .await;
        });
        tokio::task::yield_now().await;
        for _ in 0..2 {
            tokio::time::advance(interval).await;
            tokio::task::yield_now().await;
            assert!(home.isolation().unwrap().is_none());
        }
        tokio::time::advance(interval).await;
        tokio::task::yield_now().await;
        let epoch = home.isolation().unwrap().unwrap();
        assert!(epoch.route(true).is_isolated());
        assert!(cloud.isolation().unwrap().is_none());
        assert!(
            home.admit_connected(None).is_err(),
            "late Redis reply cannot undo isolation"
        );
        assert!(Arc::ptr_eq(&epoch, &home.isolation().unwrap().unwrap()));
        probes.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn timeout_fails_the_current_attempt_and_only_later_calls_can_get_a_fresh_epoch() {
        let redis = RedisState {
            namespace: "auth-rust-test".into(),
            client: Client::open(("127.0.0.1", 6379)).unwrap(), // unused; the future below injects the fault
            availability: Availability::new(Role::Home, 2),
            probe_interval: Duration::from_secs(5),
            recovery: RecoveryConfig::for_test(),
        };
        redis.availability.record_transport_failure().unwrap();
        redis.availability.admit_connected(None).unwrap();
        let timed_out = || std::future::pending::<Result<(), RedisError>>();
        assert!(redis.observe_transport(timed_out()).await.is_err());
        assert!(
            redis.availability.isolation().unwrap().is_none(),
            "success resets failure hysteresis"
        );
        assert!(
            redis.observe_transport(timed_out()).await.is_err(),
            "the threshold-crossing operation still fails"
        );
        let epoch = redis.availability.isolation().unwrap().unwrap();
        assert!(epoch.records.lock().unwrap().as_ref().unwrap().is_empty());
        assert!(
            epoch
                .route(true)
                .key(Kind::Session, &format!("r.1.{}", "x".repeat(43)))
                .is_none()
        );
    }
}
