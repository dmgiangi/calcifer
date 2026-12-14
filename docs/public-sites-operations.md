# Calcifer Studio and Hibi public sites

`app/calcifer-studio/` owns `https://calcifer.tech/`. `app/hibi/website/` owns
`https://hibi.calcifer.tech/`, `/support`, and `/privacy`. Each module has its
own Docker build context and read-only static server. They do not serve the
private dashboard, the Hibi API, or Android Digital Asset Links. The existing
exact association route stays separate from the Hibi website container.

## Build and verify

Build the two modules independently from the repository root:

```sh
docker build -t calcifer-studio:local app/calcifer-studio
python3 -B tests/smoke_public_site.py calcifer-studio calcifer-studio:local
docker build -t hibi-website:local app/hibi/website
python3 -B tests/smoke_public_site.py hibi-website hibi-website:local
```

The smoke check runs without mounting site content and compares the response
bytes with the source. It also checks that neither container answers for the
other hostname or serves API, callback, or probe paths.

## Publish and promote

Dispatch `.github/workflows/publish-public-sites.yaml` from `master`. It builds
and tests independent `linux/amd64` images, then records the verified GHCR
manifest digests. Do not deploy a mutable tag or a local image ID. Before
promotion, confirm each digest is anonymously pullable; new GHCR packages can
be private by default. Promote the digests through the Cloud web overlays and
reconcile `cloud-apps` with Flux. Keep site content inside the images; a content
update does not require a new certificate, route, or ConfigMap.

Check both sites and `/privacy` and `/support` from the LAN and public Internet
over trusted HTTPS. Both public names resolve to Cloud; keep the LAN override
for `dashboard.calcifer.tech`, not `calcifer.tech`. Verify that Hibi's App Links
and protected API still follow their existing routes. For a content rollback,
pin the previous verified site digest without changing DNS, TLS, or API state.
