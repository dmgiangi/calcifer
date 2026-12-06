use calcifer_authorization_server::{
    config::Config,
    issuer::{issuer_router, machine_router},
    login::browser_router,
    state::StateStore,
};
use std::{net::Ipv4Addr, process::ExitCode, sync::Arc};

#[tokio::main]
async fn main() -> ExitCode {
    match run().await {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("{message}");
            ExitCode::FAILURE
        }
    }
}

async fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args = std::env::args_os().skip(1).collect::<Vec<_>>();
    match args.as_slice() {
        [check] if check == "--check-config" => {
            Config::load()?;
            println!("Configuration valid; the mounted RSA signing key is usable");
        }
        [serve] if serve == "--serve" => {
            let listener = tokio::net::TcpListener::bind((Ipv4Addr::UNSPECIFIED, 8080)).await?;
            serve_application(Config::load()?, listener, None).await?;
        }
        [serve, port] if serve == "--serve-machine-preview" => {
            let port: u16 = port
                .to_str()
                .and_then(|port| port.parse().ok())
                .filter(|port| *port != 0)
                .ok_or("--serve-machine-preview requires a local port between 1 and 65535")?;
            let config = Arc::new(Config::load()?);
            // Preview only: do not expose a partially implemented issuer to cluster traffic.
            let listener = tokio::net::TcpListener::bind((Ipv4Addr::LOCALHOST, port)).await?;
            axum::serve(listener, machine_router(config)).await?;
        }
        [serve, port, fixture @ ..] if serve == "--serve-interactive-preview" || serve == "--serve-connected-preview" => {
            let port = local_port(port).ok_or("invalid interactive preview port")?;
            let fixture_port = match fixture {
                [] => None,
                [flag, port] if flag == "--google-fixture-port" => Some(local_port(port).ok_or("invalid fixture port")?),
                _ => return Err("interactive preview accepts only --google-fixture-port <local-port>".into()),
            };
            let config = Config::load()?;
            let connected = serve == "--serve-connected-preview";
            if config.state.redis.is_some() != connected {
                return Err("connected preview requires enabled Redis; interactive preview requires it disabled".into());
            }
            if connected && !config.state.redis.as_ref().is_some_and(|redis| {
                redis.host.parse::<std::net::IpAddr>().is_ok_and(|address| address.is_loopback())
            }) {
                return Err("connected preview requires a loopback Redis address".into());
            }
            let listener = tokio::net::TcpListener::bind((Ipv4Addr::LOCALHOST, port)).await?;
            serve_application(config, listener, fixture_port).await?;
        }
        _ => return Err(
            "Usage: calcifer-authorization-server --serve | --check-config | --serve-machine-preview <local-port> | --serve-interactive-preview <local-port> | --serve-connected-preview <local-port>"
                .into(),
        ),
    }
    Ok(())
}

async fn serve_application(
    config: Config,
    listener: tokio::net::TcpListener,
    fixture_port: Option<u16>,
) -> Result<(), Box<dyn std::error::Error>> {
    let store = Arc::new(StateStore::new(&config.state)?);
    let ops = store.operational_router(config.state.role);
    let config = Arc::new(config);
    let router = browser_router(Arc::clone(&config), Arc::clone(&store), fixture_port)?
        .merge(issuer_router(config, Some(Arc::clone(&store))))
        .merge(ops);
    let _probes = store.start_probes();
    axum::serve(listener, store.observe_router(router)).await?;
    Ok(())
}

fn local_port(arg: &std::ffi::OsStr) -> Option<u16> {
    arg.to_str()?.parse().ok().filter(|port| *port != 0)
}
