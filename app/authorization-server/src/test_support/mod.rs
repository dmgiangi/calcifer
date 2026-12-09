//! Shared fixtures for the HTTP, Redis, packaging, and GitOps contracts.

mod browser_contract;
mod gitops;
mod redis_contract;
mod runtime_image;

use axum::http::{HeaderMap, header};
use openidconnect::reqwest::{Client, Method, Url, redirect::Policy};
use serde_json::Value;
use std::{
    collections::BTreeMap,
    fs::{self, DirBuilder},
    net::Ipv4Addr,
    os::unix::fs::DirBuilderExt,
    path::{Path, PathBuf},
    sync::Mutex,
    time::Duration,
};
use tokio::{net::TcpListener, task::JoinHandle};

use crate::{config::Config, serve_application};

pub(super) async fn listen() -> TcpListener {
    TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap()
}

pub(super) fn base(listener: &TcpListener) -> String {
    format!("http://{}", listener.local_addr().unwrap())
}

pub(super) struct Server {
    pub base: String,
    task: JoinHandle<()>,
}

impl Drop for Server {
    fn drop(&mut self) {
        self.task.abort();
    }
}

pub(super) async fn serve(
    config: Config,
    listener: TcpListener,
    google_fixture_port: Option<u16>,
) -> Server {
    let base = base(&listener);
    let task = tokio::spawn(async move {
        assert!(
            serve_application(config, listener, google_fixture_port)
                .await
                .is_ok(),
            "fixture server stopped unexpectedly"
        );
    });
    Server { base, task }
}

pub(super) fn fixture(catalog: &str, env: &[(&str, &str)]) -> Config {
    crate::config::tests::fixture(catalog, env).unwrap()
}

fn checkout_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .canonicalize()
        .expect("could not locate the authorization-server crate")
        .ancestors()
        .find(|path| path.join("clusters").is_dir())
        .expect("could not locate the checkout containing clusters/")
        .to_path_buf()
}

pub(super) struct TempDir(PathBuf);

impl TempDir {
    pub(super) fn new() -> Self {
        let mut random = [0_u8; 16];
        getrandom::fill(&mut random).unwrap();
        let path = std::env::temp_dir().join(format!(
            "calcifer-auth-fixture-{:032x}",
            u128::from_ne_bytes(random)
        ));
        DirBuilder::new().mode(0o700).create(&path).unwrap();
        Self(path)
    }

    pub(super) fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

pub(super) fn query(params: &[(&str, &str)]) -> String {
    let mut url = Url::parse("http://127.0.0.1").unwrap();
    url.query_pairs_mut().extend_pairs(params.iter().copied());
    url.query().unwrap_or_default().to_owned()
}

pub(super) struct Browser {
    client: Client,
    cookies: Mutex<BTreeMap<String, BTreeMap<String, String>>>,
}

pub(super) struct Reply {
    pub status: u16,
    pub headers: HeaderMap,
    pub body: String,
}

impl Reply {
    pub(super) fn json(&self, expected: u16) -> Value {
        assert_eq!(self.status, expected, "unexpected HTTP status");
        serde_json::from_str(&self.body).expect("expected JSON response")
    }

    pub(super) fn header(&self, name: &str) -> &str {
        self.headers
            .get(name)
            .and_then(|value| value.to_str().ok())
            .expect("expected response header")
    }
}

impl Browser {
    pub(super) fn new() -> Self {
        Self {
            client: Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .timeout(Duration::from_secs(5))
                .build()
                .unwrap(),
            cookies: Mutex::new(BTreeMap::new()),
        }
    }

    pub(super) async fn get(&self, base: &str, path: &str) -> Reply {
        self.send(Method::GET, base, path, None, &[]).await
    }

    pub(super) async fn post(&self, base: &str, path: &str, form: &[(&str, &str)]) -> Reply {
        self.send(Method::POST, base, path, Some(form), &[]).await
    }

    pub(super) async fn send(
        &self,
        method: Method,
        base: &str,
        path: &str,
        form: Option<&[(&str, &str)]>,
        headers: &[(&str, &str)],
    ) -> Reply {
        let url = Url::parse(base).unwrap().join(path).unwrap();
        assert_eq!(
            url.host_str(),
            Some("127.0.0.1"),
            "test clients may only request loopback"
        );
        let host = url.host_str().unwrap().to_owned();
        let mut request = self.client.request(method, url);
        if let Some(values) = self
            .cookies
            .lock()
            .unwrap()
            .get(&host)
            .filter(|values| !values.is_empty())
        {
            let cookie = values
                .iter()
                .map(|(name, value)| format!("{name}={value}"))
                .collect::<Vec<_>>()
                .join("; ");
            request = request.header(header::COOKIE, cookie);
        }
        for (name, value) in headers {
            request = request.header(*name, *value);
        }
        if let Some(form) = form {
            request = request
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .body(query(form));
        }
        let response = request.send().await.expect("loopback HTTP request failed");
        {
            let mut all_cookies = self.cookies.lock().unwrap();
            let cookies = all_cookies.entry(host).or_default();
            for value in response.headers().get_all(header::SET_COOKIE) {
                let parts = value.to_str().unwrap();
                if let Some((name, value)) = parts
                    .split(';')
                    .next()
                    .and_then(|pair| pair.split_once('='))
                {
                    if value.is_empty()
                        || parts
                            .split(';')
                            .any(|part| part.trim().eq_ignore_ascii_case("Max-Age=0"))
                    {
                        cookies.remove(name);
                    } else {
                        cookies.insert(name.into(), value.into());
                    }
                }
            }
        }
        let status = response.status().as_u16();
        let headers = response.headers().clone();
        let body = response.text().await.expect("expected HTTP body");
        Reply {
            status,
            headers,
            body,
        }
    }
}

pub(super) async fn csrf(browser: &Browser, base: &str) -> (String, String) {
    let response = browser.get(base, "/login/csrf").await.json(200);
    (
        response["parameterName"].as_str().unwrap().into(),
        response["token"].as_str().unwrap().into(),
    )
}
