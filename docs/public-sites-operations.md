# Calcifer Studio and Hibi public sites

`app/homepage/` owns `https://calcifer.tech/`. `app/hibi/website/` owns
`https://hibi.calcifer.tech/`, `/support`, and `/privacy`. Each module has its
own Docker build context and read-only static server. They do not serve the
private dashboard, the Hibi API, or Android Digital Asset Links. The existing
exact association route stays separate from the Hibi website container.

## Build and verify

Build the two modules independently from the repository root:

```sh
docker build -t calcifer-studio:local app/homepage
python3 -B tests/smoke_public_site.py calcifer-studio calcifer-studio:local
docker build -t hibi-website:local app/hibi/website
python3 -B tests/smoke_public_site.py hibi-website hibi-website:local
```

The smoke check runs without mounting site content. It checks the rendered Hibi
HTML, the portal’s built assets and the unchanged static files against their
sources. It also checks that neither container answers for the other hostname
or serves API, callback, or probe paths.

## Publish and promote

After approval, dispatch `publish-public-sites.yaml` on `master` with
`site=hibi-website`. It builds and smoke-tests the `linux/amd64` image, verifies
its manifest and anonymous pull access, and creates `hibi-wer-<commit>` on
GitHub. A push does not publish anything. The workflow never updates Flux pins
or contacts Kubernetes.

For a separately approved promotion, verify anonymous pull access and update the
corresponding Cloud web overlay to the manifest digest, not a mutable tag or local image ID.
Keep site content inside the image; a content-only update does not require a
new certificate, route, or ConfigMap.

Check both sites and `/privacy` and `/support` from the LAN and public Internet
over trusted HTTPS. Both public names resolve to Cloud; keep the LAN override
for `dashboard.calcifer.tech`, not `calcifer.tech`. Verify that Hibi's App Links
and protected API still follow their existing routes. For a content rollback,
pin the previous verified site digest without changing DNS, TLS, or API state.

## Hibi account deletion rollout gate

- Obtain separate approval to dispatch the image publication workflows and to deploy. In `required` mode, gate rollout on acceptance of the deletion journal and restore fence. In explicitly approved `database-only` mode, verify live deletion and disclose that a disaster restore from an earlier backup can bring back deleted data. The default website image does not serve the portal or advertise deletion.
- Render `kubectl kustomize clusters/calcifer-cloud/apps/hibi-shared-spaces-candidate/account-deletion-database-only-preview` locally for the no-journal rollout. The `account-deletion-preview` base renders `required` mode and narrow journal egress instead. Neither is referenced by Flux; do not apply the preview image pins. Both limit the Google proxy to two fixed targets and disable Traefik access logging and tracing on deletion API routes. Website `HIBI_ACCOUNT_DELETION_PORTAL=preview` allows direct access and assets without advertising the portal.
- Validate the dedicated Google Web client’s exact redirect URI: `https://api.hibi.calcifer.tech/api/v1/account-deletion/web/callback`. Compare it with both the backend authorization redirect and code exchange. The Cloud backend references the operator-provisioned Secret `hibi/hibi-deletion-web`, key `client-secret`; the dedicated public client ID lives in the backend overlay. Do not change the Android OAuth client or commit the Web client secret.
- In `required` mode, restore a pre-deletion snapshot to an isolated database. Verify replay removes the deleted data and spaces, invalidates old credentials and preserves unrelated accounts. Confirm a missing or stale journal keeps the API fenced, and verify which of the seven daily snapshots still require each record. For `database-only`, follow the no-journal restore procedure in [Hibi backend operations](../app/hibi/backend/OPERATIONS.md).
- After separate approval to deploy, smoke-test the actual HTTPS flow with a disposable admitted Google identity only. Cancel first; verify there is no deletion request. Then confirm once, check another device loses access, and verify that a remaining member can still use the space. Do not test with a personal account.
- Verify the HTTPS smoke did not leave callback queries or credentials in logs or traces. Only after the HTTPS smoke passes, set `HIBI_ACCOUNT_DELETION_PORTAL=enabled` in the separately approved Cloud promotion to expose navigation and the deletion notice. With separate approval for Play submission, manually enter `https://hibi.calcifer.tech/delete-account` in Play Console.
