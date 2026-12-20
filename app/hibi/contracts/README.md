# Hibi HTTP contracts

## Google sign-in and registration

`POST /api/v1/auth/google/session` accepts a JSON object with `id_token` (the Google assertion containing the nonce from `POST /api/v1/auth/google/challenge`) and an optional `activation_code`. Omit the code for ordinary sign-in. When signup is open, this creates a fresh account for a previously unbound Google subject; a bound subject whose admission was removed remains denied. No memberships or extra permissions are granted by registration. In private mode, a one-time owner activation code must be exactly 64 lowercase ASCII hex characters, without whitespace. `null`, non-string values and invalid strings are not omissions.

A supplied code is rejected in open mode and never falls back to ordinary sign-in. A malformed value, nonmatching, expired or reused code, invalid assertion or challenge, or existing Google admission or binding all give `401` with `{"error":"unauthorized"}` and `WWW-Authenticate: Bearer`. Malformed JSON envelopes are still request errors. Responses use `Cache-Control: no-store`. Success has the same response (`access_token`, `refresh_token`, `expires_in`) as ordinary sign-in. Activation consumes one operator-installed approval and creates a new Google admission, account, binding and session without inheriting any legacy data or time-read permission. Later sign-ins omit the code. Do not log the assertion or code. See [backend operations](../backend/OPERATIONS.md#issue-an-owner-activation-code-only-in-private-mode) for private issuance.

## Account deletion contract (not yet deployed)

Android and the public web portal use `DELETE /api/v1/account` on `https://api.hibi.calcifer.tech` only after explicit confirmation. Android sends `Authorization: Bearer <credential>`; the browser sends a deletion-scoped cookie with `credentials: 'include'`. Send no request body or query string; even JSON `null` is a body. The credential selects the account; there is no target ID parameter. A Google assertion or authorization code is not a deletion credential. The separate `POST /api/v1/account` bootstrap contract is unchanged.

| Operation | Request | Successful response |
| --- | --- | --- |
| `GET /api/v1/account-deletion/web/login` | Top-level navigation | `303` to Google with `scope=openid`, state, nonce and PKCE S256 challenge; sets a 180-second HttpOnly browser binding |
| `GET /api/v1/account-deletion/web/callback` | Google redirect with code and state; browser-binding cookie | `303` to `https://hibi.calcifer.tech/delete-account`; sets a 300-second Secure, HttpOnly, SameSite=Strict, host-only deletion cookie; denied flows redirect with `?login=failed` |
| `GET /api/v1/account-deletion/web/session` | Deletion cookie from the portal origin | `204` if still valid; no credentials in the response body |
| `DELETE /api/v1/account` | Hibi Android bearer or deletion cookie from the portal origin; no body or query | `204` with no response body, only after durable completion; clears the web cookie |

The backend exchanges authorization codes at `https://oauth2.googleapis.com/token`, verifies the dedicated audience, issuer and nonce, and looks up the existing binding without registering users. Configure the dedicated `HIBI_GOOGLE_DELETION_WEB_CLIENT_ID` with the exact redirect URI `https://api.hibi.calcifer.tech/api/v1/account-deletion/web/callback` and mount its secret via `HIBI_GOOGLE_DELETION_WEB_CLIENT_SECRET_FILE`. Both are required to enable the web routes. The explicit `HIBI_GOOGLE_KEYS_PROXY` must permit the fixed token authority in addition to Google's public signing-key authority. Exclude the callback query from ingress access logs and do not log the code, token response, or cookies.

Missing or unusable credentials on the session and deletion endpoints return `401`; unexpected deletion body or query parameters return `400`. Rate limits return `429`; unavailable deletion or verification returns `503`. Responses use `Cache-Control: no-store`. Credentialed CORS is limited to `https://hibi.calcifer.tech`; cookie authorization also checks that exact `Origin`. A Google token, a web cookie on another resource, and a deletion grant sent as a bearer are insufficient. An uncertain result is not success and must not trigger an automatic deletion retry.

## Shopping

`openapi.yaml` describes the five existing Shopping operations and the v1 catalog extension. It uses OpenAPI 3.1 in JSON syntax (valid YAML), so the test harnesses can read it without a YAML dependency. `shopping-examples.json` remains the twelve legacy exchanges used by the Rust and Android Shopping tests. An absent body means no wire bytes; JSON `null` is a body. Item writes may omit `quantity` and `note`, send `null`, or supply text. Responses always include both keys, using `null` for missing text.

The new synthetic exchanges are in `openapi.yaml` under `x-catalog-examples`, separate from the legacy cases and tracked by Android's existing test-asset build. Exchanges use `operationId`, `pathParameters`, `status`, and, where applicable, `queryString` without the leading `?`, `requestHeaders`, `request`, and `responseHeaders`. A structured JSON response uses `response`. For assets use `responseMediaType` and UTF-8 `responseText` verbatim (including its final newline); do not parse and reserialize the bytes before hashing. `catalogManifestV1` and the four asset exchanges describe one complete synthetic publication. The verified selection and manual alias examples use identical `500 g` quantity text. Only the verified selection returns `catalogProductId`. The inconsistent selection and `itemWithOmittedText` in the legacy file also omit that field.

`validate.py` is a Python 3 standard-library checker for the subset of OpenAPI used here, not a general linter or source-bundle validator. The standalone command checks both sets of examples, including the catalog media types, headers, bodyless 304, and agreement between manifest paths, asset digests and exact fixture bytes. `--actual` still checks a captured legacy Shopping router response. OpenSpec's `hibi-shared-shopping` owns Shopping behavior such as membership; `hibi-shopping-catalog-contracts` owns the bundle and audit rules. The blank-name legacy fixture is structurally valid JSON but fails the post-trim name rule, which the router tests cover.

## Run the checks

From the repository root:

```sh
python3 app/hibi/contracts/validate.py
```

### Rust provider

Use a fresh, disposable PostgreSQL 16 database. The tests create schemas, run the Hibi migrations and write data. Never set `HIBI_TEST_DATABASE_URL` to a production or shared database. A passwordless loopback-only Docker fixture, using a locally available `postgres:16.8` image:

```bash
(
  set -euo pipefail
  fixture=$(docker run --pull=never --rm -d -e POSTGRES_HOST_AUTH_METHOD=trust -p 127.0.0.1::5432 postgres:16.8)
  trap 'docker stop "$fixture" >/dev/null' EXIT
  for attempt in {1..60}; do
    docker exec "$fixture" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break
    sleep 1
  done
  address=$(docker port "$fixture" 5432/tcp)
  [[ "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]
  export HIBI_TEST_DATABASE_URL="postgresql://postgres@$address/postgres"
  cd app/hibi/backend
  cargo test --locked postgres_shopping -- --ignored
)
```

This runs the Shopping behavior tests, including personal cart ordering across members, and `postgres_shopping_openapi_contract`, which sends sample requests through the real Axum router. To check Google sign-in and owner activation instead, run `cargo test --locked google_sessions_contract -- --ignored` against the disposable fixture. The contract test validates status, media type, required headers, JSON or empty bytes, and expected data after mapping synthetic IDs to the IDs created by PostgreSQL. The **Check Hibi Shopping contracts** GitHub workflow runs the validator, PostgreSQL provider checks, and a separate emulator job for the Android consumer without publishing anything.

### Android consumer

From `app/hibi/android`, use a disposable API 36+ emulator and set `ANDROID_SERIAL` to its serial. No HTTP backend or credentials are needed:

```sh
./gradlew :app:connectedIntegrationAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.calcifer.hibi.demo.HibiShoppingTest
```

Both integration and design instrumentation builds validate the contract before packaging the same two documents as test-only assets. For design, use `:app:connectedDesignAndroidTest -PhibiTestBuildType=design` with the same class filter. `HibiShoppingTest` checks method, resolved path, expected success status and actual request JSON against those assets. It feeds shared responses through the real Shopping decoder and compares the decoded model. Neither the production APK nor the backend binary includes the contract artifacts.

PRs changing Android or the contract run the focused `HibiShoppingTest` class on a fresh API 36 emulator without a backend. The existing `:app:verifyIntegration` also requires this class to pass on each selected AVD before running the browser scenarios.

If the Gradle connected runner is unavailable offline but the APK build is cached, run the same instrumentation directly:

```sh
./gradlew --offline :app:assembleIntegration :app:assembleIntegrationAndroidTest
adb -s "$ANDROID_SERIAL" install -r app/build/outputs/apk/integration/app-integration.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/integration/app-integration-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -r -e class io.calcifer.hibi.demo.HibiShoppingTest \
  io.calcifer.hibi.fixture.test/androidx.test.runner.AndroidJUnitRunner
```

Check for the runner's `OK` test summary, not just the `adb` exit status. Use `--offline` with Cargo too if its dependencies are already cached.

## Drift checks and handoff

To reproduce the drift demonstration on a disposable verification checkout, rename **only the response** `note` property to `memo` in the `Item` schema (including its `required` list) and in the corresponding item response examples, including the nested list. Leave request examples and app code unchanged. The standalone check should pass for the now-consistent synthetic exchanges. The Rust test should fail because the actual item lacks `memo`. Android should fail because the actual decoder loses the non-null note. Restore the documents and verify that both suites pass again. Changing only the OpenAPI schema should instead fail the standalone example check.

For standalone catalog drift checks, change a copy of the examples: add a body to the 304, remove its ETag, change a hex digest to uppercase, remove the final newline from an asset, or send a manual draft with a `productId`. Each should fail validation. These checks do not exercise live catalog endpoints or malformed-context tolerance; those are conformance checks for the backend and alignment changes.
