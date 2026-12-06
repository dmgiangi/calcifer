//! Authorization server configuration, protocol handlers, and HTTP runtime.

use std::sync::Arc;

use config::Config;
use state::StateStore;
use tokio::{net::TcpListener, task::JoinHandle};

mod browser_sessions;
pub mod config;
mod forward_auth;
mod google;
pub mod interactive;
pub mod issuer;
pub mod keys;
pub mod login;
pub mod state;

#[cfg(test)]
mod test_support;

pub async fn serve_application(
    config: Config,
    listener: TcpListener,
    fixture_port: Option<u16>,
) -> Result<(), Box<dyn std::error::Error>> {
    let store = Arc::new(StateStore::new(&config.state)?);
    let ops = store.operational_router(config.state.role);
    let config = Arc::new(config);
    let router = login::browser_router(Arc::clone(&config), Arc::clone(&store), fixture_port)?
        .merge(issuer::issuer_router(config, Some(Arc::clone(&store))))
        .merge(ops);
    let _probes = AbortOnDrop(store.start_probes());
    axum::serve(listener, store.observe_router(router)).await?;
    Ok(())
}

struct AbortOnDrop(Option<JoinHandle<()>>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        if let Some(task) = &self.0 {
            task.abort();
        }
    }
}
