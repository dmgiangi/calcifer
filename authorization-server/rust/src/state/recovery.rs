//! Home recovery under an expiring Redis lease and gate.

use super::{
    Availability, INIT, LocalEpoch, Mode, Phase, RedisState, StateConfig, Unavailable, control,
    random,
};
use redis::aio::MultiplexedConnection;
use std::{sync::Arc, time::Duration};
use tokio::time::Instant;

const CLAIM: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
if redis.call('EXISTS', KEYS[2], KEYS[3]) ~= 0 then return 0 end
redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
redis.call('SET', KEYS[3], ARGV[2], 'PX', ARGV[4])
return 1";

const ADVANCE: &str = "
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
if redis.call('GET', KEYS[2]) ~= ARGV[2] or redis.call('GET', KEYS[3]) ~= ARGV[2] then return 0 end
redis.call('SET', KEYS[4], ARGV[2])
redis.call('SET', KEYS[1], ARGV[3])
redis.call('DEL', KEYS[2], KEYS[3])
return 1";

pub(super) struct RecoveryConfig {
    minimum_isolation: Duration,
    stable_success: Duration,
    lease_ms: i64,
    gate_ms: i64,
    drain: Duration,
}

impl RecoveryConfig {
    pub(super) fn new(config: &StateConfig) -> Result<Self, &'static str> {
        let millis = |ttl: Duration| {
            i64::try_from(ttl.as_millis())
                .ok()
                .filter(|value| *value > 0)
                .ok_or("invalid Redis recovery TTL")
        };
        Ok(Self {
            minimum_isolation: config.minimum_isolation,
            stable_success: config.stable_success,
            lease_ms: millis(config.lease_ttl)?,
            gate_ms: millis(config.gate_ttl)?,
            drain: config.drain,
        })
    }

    #[cfg(test)]
    pub(super) fn for_test() -> Self {
        Self {
            minimum_isolation: Duration::from_secs(15),
            stable_success: Duration::from_secs(30),
            lease_ms: 30_000,
            gate_ms: 20_000,
            drain: Duration::from_secs(3),
        }
    }
}

#[derive(Clone)]
pub(super) struct Isolation {
    pub(super) epoch: Arc<LocalEpoch>,
    since: Instant,
    stable_since: Option<Instant>,
}

impl Isolation {
    pub(super) fn new(epoch: Arc<LocalEpoch>) -> Self {
        Self {
            epoch,
            since: Instant::now(),
            stable_since: None,
        }
    }
}

#[derive(Clone)]
pub(super) struct Attempt {
    expected: u64,
    owner: String,
}

pub(super) struct Control {
    pub(super) generation: u64,
    pub(super) gate: Option<String>,
    lease: Option<String>,
    last_recovery: Option<String>,
}

impl Control {
    fn owns(&self, attempt: &Attempt) -> bool {
        self.lease.as_ref() == Some(&attempt.owner) || self.gate.as_ref() == Some(&attempt.owner)
    }
}

impl RedisState {
    fn control_command(&self, script: &str) -> redis::Cmd {
        let mut cmd = redis::cmd("EVAL");
        cmd.arg(script).arg(4);
        for key in ["generation", "lease", "gate", "last-recovery"] {
            cmd.arg(control(&self.namespace, key));
        }
        cmd
    }

    pub(super) async fn read_control(
        &self,
    ) -> Result<(MultiplexedConnection, Control), Unavailable> {
        let mut conn = self
            .observe_transport(self.client.get_multiplexed_async_connection())
            .await?;
        let (generation, lease, gate, last_recovery): (
            String,
            Option<String>,
            Option<String>,
            Option<String>,
        ) = self.query(&mut conn, &self.control_command(INIT)).await?;
        let generation = generation
            .parse::<u64>()
            .ok()
            .filter(|n| *n > 0 && n.to_string() == generation)
            .ok_or(Unavailable)?;
        Ok((
            conn,
            Control {
                generation,
                gate,
                lease,
                last_recovery,
            },
        ))
    }

    pub(super) async fn probe(self: &Arc<Self>) {
        if matches!(self.availability.isolation(), Ok(None)) {
            let _ = self.connected_route().await;
            return;
        }
        let _ = self.recovery_probe().await;
    }

    async fn recovery_probe(&self) -> Result<(), Unavailable> {
        let (mut conn, observed) = match self.read_control().await {
            Ok(result) => result,
            Err(error) => {
                self.availability.telemetry.unavailable(false);
                self.availability.interrupt_stable_window()?;
                return Err(error);
            }
        };
        self.availability
            .telemetry
            .control_observed(observed.generation);
        let Some(attempt) = self.availability.next_attempt(&observed, &self.recovery)? else {
            return Ok(());
        };
        // Retain the attempt on ambiguous replies. Only a later control read resolves it;
        // neither the claim nor the advance is ever automatically replayed.
        let mut claim = self.control_command(CLAIM);
        claim
            .arg(attempt.expected)
            .arg(&attempt.owner)
            .arg(self.recovery.lease_ms)
            .arg(self.recovery.gate_ms);
        if !self.query::<bool>(&mut conn, &claim).await? {
            self.availability.defer(&attempt)?;
            return Ok(());
        }
        tokio::time::sleep(self.recovery.drain).await;
        let next = attempt.expected.checked_add(1).ok_or(Unavailable)?;
        let mut advance = self.control_command(ADVANCE);
        advance.arg(attempt.expected).arg(&attempt.owner).arg(next);
        if self.query::<bool>(&mut conn, &advance).await? {
            self.availability.telemetry.control_observed(next);
            self.availability.finish(&attempt)?;
        }
        // A negative response also goes through observation; an unexpired lease
        // from this attempt may still be present even if the gate has expired.
        Ok(())
    }
}

impl Availability {
    fn interrupt_stable_window(&self) -> Result<(), Unavailable> {
        if let Mode::Isolated(isolation) = &mut *self.mode.lock().map_err(|_| Unavailable)? {
            isolation.stable_since = None;
        }
        Ok(())
    }

    fn next_attempt(
        &self,
        observed: &Control,
        config: &RecoveryConfig,
    ) -> Result<Option<Attempt>, Unavailable> {
        let mut mode = self.mode.lock().map_err(|_| Unavailable)?;
        match &mut *mode {
            Mode::Connected { .. } => Ok(None),
            Mode::Isolated(isolation) => {
                let now = Instant::now();
                let stable = *isolation.stable_since.get_or_insert(now);
                if observed.lease.is_some()
                    || observed.gate.is_some()
                    || now - isolation.since < config.minimum_isolation
                    || now - stable < config.stable_success
                {
                    return Ok(None);
                }
                if observed.generation == u64::MAX {
                    return Err(Unavailable);
                }
                let attempt = Attempt {
                    expected: observed.generation,
                    owner: random()?,
                };
                *mode = Mode::Recovering {
                    isolation: isolation.clone(),
                    attempt: attempt.clone(),
                };
                self.telemetry.phase(Phase::Recovering);
                Ok(Some(attempt))
            }
            Mode::Recovering { isolation, attempt } => {
                // A higher generation is also safe if another Home replica advanced it:
                // the necessary fence already exists and must not be advanced twice.
                let our_commit = observed.generation > attempt.expected
                    && observed.last_recovery.as_ref() == Some(&attempt.owner);
                let already_fenced =
                    observed.generation > attempt.expected && !observed.owns(attempt);
                if our_commit || already_fenced {
                    Self::discard(isolation)?;
                    *mode = Mode::Connected { failures: 0 };
                    self.telemetry.phase(if observed.gate.is_some() {
                        Phase::Recovering
                    } else {
                        Phase::Connected
                    });
                    self.telemetry.recovery(true);
                } else if observed.generation == attempt.expected && !observed.owns(attempt) {
                    isolation.stable_since = None;
                    *mode = Mode::Isolated(isolation.clone());
                    self.telemetry.phase(Phase::Isolated);
                    self.telemetry.recovery(false);
                }
                Ok(None)
            }
        }
    }

    fn finish(&self, confirmed: &Attempt) -> Result<(), Unavailable> {
        let mut mode = self.mode.lock().map_err(|_| Unavailable)?;
        if let Mode::Recovering { isolation, attempt } = &*mode
            && attempt.owner == confirmed.owner
        {
            Self::discard(isolation)?;
            *mode = Mode::Connected { failures: 0 };
            self.telemetry.phase(Phase::Connected);
            self.telemetry.recovery(true);
        }
        Ok(())
    }

    fn defer(&self, rejected: &Attempt) -> Result<(), Unavailable> {
        let mut mode = self.mode.lock().map_err(|_| Unavailable)?;
        if let Mode::Recovering { isolation, attempt } = &mut *mode
            && attempt.owner == rejected.owner
        {
            isolation.stable_since = None;
            *mode = Mode::Isolated(isolation.clone());
            self.telemetry.phase(Phase::Isolated);
            self.telemetry.recovery(false);
        }
        Ok(())
    }

    fn discard(isolation: &Isolation) -> Result<(), Unavailable> {
        // Old bound requests cannot continue using the discarded epoch even if
        // they still hold an Arc. Old Redis records already carry individual TTLs;
        // let Redis expire them without a database-wide SCAN privilege or sweep.
        isolation
            .epoch
            .records
            .lock()
            .map_err(|_| Unavailable)?
            .take();
        Ok(())
    }
}
