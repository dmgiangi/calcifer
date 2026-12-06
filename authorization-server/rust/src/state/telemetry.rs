//! Kubernetes health and Prometheus state telemetry.

use super::{StateStore, Store};
use crate::config::Role;
use axum::{
    Json, Router,
    extract::{Request, State},
    http::{StatusCode, header},
    middleware::{self, Next},
    response::IntoResponse,
    routing::get,
};
use serde_json::json;
use std::{
    collections::BTreeMap,
    fmt::Write,
    sync::{Arc, Mutex},
    time::Instant,
};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) enum Phase {
    #[default]
    Connected,
    Isolated,
    Recovering,
}

impl Phase {
    const ALL: [Self; 3] = [Self::Connected, Self::Isolated, Self::Recovering];

    fn label(self) -> &'static str {
        match self {
            Self::Connected => "CONNECTED",
            Self::Isolated => "ISOLATED",
            Self::Recovering => "RECOVERING",
        }
    }
}

fn role_label(role: Role) -> &'static str {
    match role {
        Role::Cloud => "CLOUD",
        Role::Home => "HOME",
    }
}

pub(super) struct Telemetry {
    role: Role,
    state: Mutex<Snapshot>,
}

#[derive(Clone, Default)]
struct Snapshot {
    mode: Phase,
    generation: Option<u64>,
    reachable: bool,
    standalone: bool,
    failures: u64,
    transitions: [[u64; 3]; 3],
    recoveries: [u64; 2],
}

impl Snapshot {
    fn ready(&self) -> bool {
        self.standalone
            || self.mode == Phase::Isolated
            || (self.mode == Phase::Connected && self.reachable && self.generation.is_some())
    }
}

impl Telemetry {
    pub(super) fn new(role: Role) -> Self {
        Self {
            role,
            state: Mutex::default(),
        }
    }

    pub(super) fn control_observed(&self, generation: u64) {
        if let Ok(mut snapshot) = self.state.lock() {
            snapshot.reachable = true;
            snapshot.generation = Some(generation);
        }
    }

    pub(super) fn unavailable(&self, transport_failure: bool) {
        if let Ok(mut snapshot) = self.state.lock() {
            snapshot.reachable = false;
            if transport_failure {
                snapshot.failures = snapshot.failures.saturating_add(1);
                if snapshot.failures == 1 {
                    eprintln!(
                        "{}",
                        json!({"event":"authorization_state_redis_unavailable", "role":role_label(self.role)})
                    );
                }
            }
        }
    }

    pub(super) fn phase(&self, to: Phase) {
        if let Ok(mut snapshot) = self.state.lock()
            && snapshot.mode != to
        {
            let from = snapshot.mode;
            let value = &mut snapshot.transitions[from as usize][to as usize];
            *value = value.saturating_add(1);
            snapshot.mode = to;
            eprintln!(
                "{}",
                json!({"event":"authorization_state_transition", "role":role_label(self.role),
                "from":from.label(), "to":to.label(), "generation":snapshot.generation})
            );
        }
    }

    pub(super) fn recovery(&self, committed: bool) {
        if let Ok(mut snapshot) = self.state.lock() {
            let value = &mut snapshot.recoveries[usize::from(committed)];
            *value = value.saturating_add(1);
            eprintln!(
                "{}",
                json!({"event":"authorization_state_recovery", "role":role_label(self.role),
                "outcome":if committed { "success" } else { "deferred" }, "generation":snapshot.generation})
            );
        }
    }
}

#[derive(Default)]
pub(super) struct HttpMetrics(Mutex<BTreeMap<u16, (u64, u128)>>);

async fn observe_request(
    State(store): State<Arc<StateStore>>,
    request: Request,
    next: Next,
) -> axum::response::Response {
    let started = Instant::now();
    let response = next.run(request).await;
    if let Ok(mut outcomes) = store.requests.0.lock() {
        let (count, elapsed_us) = outcomes.entry(response.status().as_u16()).or_default();
        *count = count.saturating_add(1);
        *elapsed_us = elapsed_us.saturating_add(started.elapsed().as_micros());
    }
    response
}

struct Operations {
    store: Arc<StateStore>,
    role: Role,
}

impl StateStore {
    pub fn operational_router(self: &Arc<Self>, role: Role) -> Router {
        Router::new()
            .route(
                "/actuator/health/liveness",
                get(|| async { Json(json!({"status":"UP"})) }),
            )
            .route("/actuator/health/readiness", get(readiness))
            .route("/actuator/health", get(readiness))
            .route("/actuator/prometheus", get(metrics))
            .with_state(Arc::new(Operations {
                store: Arc::clone(self),
                role,
            }))
    }

    pub fn observe_router(self: &Arc<Self>, router: Router) -> Router {
        router.layer(middleware::from_fn_with_state(
            Arc::clone(self),
            observe_request,
        ))
    }

    fn snapshot(&self) -> Snapshot {
        match &self.backend {
            Store::Local(_) => Snapshot {
                standalone: true,
                ..Snapshot::default()
            },
            Store::Redis(redis) => redis
                .availability
                .telemetry
                .state
                .lock()
                .map(|snapshot| snapshot.clone())
                .unwrap_or_default(),
        }
    }
}

async fn readiness(State(ops): State<Arc<Operations>>) -> impl IntoResponse {
    let snapshot = ops.store.snapshot();
    let ready = snapshot.ready();
    let status = if ready { "UP" } else { "OUT_OF_SERVICE" };
    (
        if ready {
            StatusCode::OK
        } else {
            StatusCode::SERVICE_UNAVAILABLE
        },
        Json(json!({
            "status":status, "components":{"authorizationState":{"status":status,"details":{
                "role":role_label(ops.role),"mode":snapshot.mode.label(),"generation":snapshot.generation,
                "redisReachable":snapshot.reachable,"statefulReady":ready
            }}}
        })),
    )
}

async fn metrics(State(ops): State<Arc<Operations>>) -> impl IntoResponse {
    let snapshot = ops.store.snapshot();
    let labels = format!(
        "application=\"authorization-server\",role=\"{}\"",
        role_label(ops.role)
    );
    let mut body = String::new();
    let _ = writeln!(
        body,
        "# TYPE authorization_state_redis_reachable gauge\nauthorization_state_redis_reachable{{{labels}}} {}",
        u8::from(snapshot.reachable)
    );
    let _ = writeln!(
        body,
        "# TYPE authorization_state_generation gauge\nauthorization_state_generation{{{labels}}} {}",
        snapshot.generation.unwrap_or(0)
    );
    body.push_str("# TYPE authorization_state_mode gauge\n");
    for mode in Phase::ALL {
        let _ = writeln!(
            body,
            "authorization_state_mode{{{labels},mode=\"{}\"}} {}",
            mode.label(),
            u8::from(snapshot.mode == mode)
        );
    }
    let _ = writeln!(
        body,
        "# TYPE authorization_state_redis_failures_total counter\nauthorization_state_redis_failures_total{{{labels}}} {}",
        snapshot.failures
    );
    body.push_str("# TYPE authorization_state_transitions_total counter\n");
    for from in Phase::ALL {
        for to in Phase::ALL {
            if from != to {
                let _ = writeln!(
                    body,
                    "authorization_state_transitions_total{{{labels},from=\"{}\",to=\"{}\"}} {}",
                    from.label(),
                    to.label(),
                    snapshot.transitions[from as usize][to as usize]
                );
            }
        }
    }
    body.push_str("# TYPE authorization_state_recovery_total counter\n");
    for (outcome, count) in ["deferred", "success"].into_iter().zip(snapshot.recoveries) {
        let _ = writeln!(
            body,
            "authorization_state_recovery_total{{{labels},outcome=\"{outcome}\"}} {count}"
        );
    }
    if let Ok(outcomes) = ops.store.requests.0.lock() {
        body.push_str("# TYPE http_server_requests_seconds summary\n");
        for (status, (count, elapsed_us)) in &*outcomes {
            let _ = writeln!(
                body,
                "http_server_requests_seconds_count{{{labels},status=\"{status}\"}} {count}"
            );
            let _ = writeln!(
                body,
                "http_server_requests_seconds_sum{{{labels},status=\"{status}\"}} {}.{:06}",
                elapsed_us / 1_000_000,
                elapsed_us % 1_000_000
            );
        }
    }
    (
        [(
            header::CONTENT_TYPE,
            "text/plain; version=0.0.4; charset=utf-8",
        )],
        body,
    )
}
