# Hibi Shopping HTTP contracts

`openapi.yaml` describes the five existing Shopping operations. It uses OpenAPI 3.1 in JSON syntax (valid YAML), so the test harnesses can read it without a YAML dependency. `shopping-examples.json` names synthetic exchanges by `operationId`, path parameters and HTTP status. An absent `request` or `response` key means no wire body; JSON `null` is a body. Item writes may omit `quantity` and `note`, send `null`, or supply text. The provider always returns both keys, using `null` for missing text.

`validate.py` uses only the Python 3 standard library. It checks the profile used here (local component references, JSON bodies, UUIDs, object/array/string/null schemas, required keys and headers, string bounds and constants). It rejects unsupported schema keywords rather than silently ignoring constraints. It is not a general OpenAPI linter. OpenSpec's `hibi-shared-shopping` remains the source for Shopping behavior such as membership. Existing router tests also check trimming and control-character rejection. The blank-name example is structurally valid JSON but fails the post-trim name rule.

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

This runs the two existing behavior tests and `postgres_shopping_openapi_contract`, which sends sample requests through the real Axum router. The contract test validates status, media type, required headers, JSON or empty bytes, and expected data after mapping synthetic IDs to the IDs created by PostgreSQL. The **Check Hibi Shopping contracts** GitHub workflow runs the validator, PostgreSQL provider checks, and a separate emulator job for the Android consumer without publishing anything.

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
  io.calcifer.hibi.demo.fixture.test/androidx.test.runner.AndroidJUnitRunner
```

Check for the runner's `OK` test summary, not just the `adb` exit status. Use `--offline` with Cargo too if its dependencies are already cached.

## Drift checks and handoff

To reproduce the drift demonstration on a disposable verification checkout, rename **only the response** `note` property to `memo` in the `Item` schema (including its `required` list) and in the corresponding item response examples, including the nested list. Leave request examples and app code unchanged. The standalone check should pass for the now-consistent synthetic exchanges. The Rust test should fail because the actual item lacks `memo`. Android should fail because the actual decoder loses the non-null note. Restore the documents and verify that both suites pass again. Changing only the OpenAPI schema should instead fail the standalone example check.

`agree-hibi-shopping-catalog-contracts` can extend this verified baseline with catalog endpoints and `catalogContext`. Neither is part of this change.
