# Local verification and production handoff

## Local gates passed

- Rust issuer: 31 regular tests; focused disposable Redis contract and GitOps rehearsal; formatting. The Redis suite covers same-session reuse revocation, parallel redeemers, cross-instance/restart behavior, expiry, lost mutation acknowledgments, outage, and generation fencing.
- Android: fixture APK and instrumentation APK builds and lint with Temurin 25.0.2; 12 focused auth/session instrumentation tests, including the Android Keystore and late-response logout. The Android 17 launcher/widget test and visual verification also passed (`build/verification/hibi-api37/verify.kDjEmJ/` under `app/hibi-android/`).
- Hibi API: all 6 existing Rust tests passed, with no API code or deployment changes.
- Real browser/Rust issuer/Redis/Hibi API integration: all three scenarios passed on **Android 16 (API 36)** and **Android 17 (API 37)**. Each OS verified interactive sign-in and consent, silent process restoration, one refresh for overlapping calls after expiry, use of the replacement credential, rejection of obsolete state, and denial to an ineligible user. Sanitized evidence: `app/hibi-android/build/hibi-authenticated/run.8w0trqo3/results.json`.

## Compatibility rehearsal

| Scenario | Local outcome |
| --- | --- |
| Updated APK with prior code-only Rust issuer | Sign-in and protected time passed; no refresh. `run.z4qza96y` |
| Prior APK with refresh enabled in the candidate issuer | Sign-in and protected time passed; zero offline-approval submissions. `run.4bleyzz3` |
| Updated APK with candidate issuer and code-only catalog | Sign-in and protected time passed; zero offline-approval submissions. `run.44jk4ewr` |
| In-place APK rollback on a disposable Android 17 emulator | Previous code built as version 3 installed over the current version 1 fixture with the same package and signing certificate. |
| Both issuer overlays | Cloud and Home rendered and the offline GitOps contract passed. |

Runs refer to the ignored local `app/hibi-android/build/hibi-authenticated/` reports. The compatibility rehearsals use normal access-token lifetime, not the short lifetime used to drive concurrency in the renewal test.

## Approved issuer rollout — December 7, 2026

- Source: `2ac0a2aafaf028dc25635b55e5dc7599a438ea61`. [CI candidate run](https://github.com/dmgiangi/calcifer/actions/runs/47828756684) passed the Rust, Redis, GitOps and exact `linux/amd64` runtime image checks. [Publication run](https://github.com/dmgiangi/calcifer/actions/runs/47829074037) published that artifact as `0.5.0-rc.1`, without rebuilding, at `sha256:89a3c8bb32179e5e3c0121483e540329333335c60da1c680420118c8a4bcecbc`.
- Promotion `f067cd65ed35d4b41b938ac49bee8ea7e64e38fb` was pushed at 13:19 UTC. The offline render rehearsal passed with the exact digest; the promotion changed only the two overlay image pins. Cloud and Home both reconciled that revision with Flux Ready and ran pods at the verified digest. Liveness and readiness were UP, Redis stayed connected in the same generation, and OIDC discovery and JWKS were unchanged on both roles. Neither advertises refresh; the Hibi API still responds `401` without authorization. No authenticated production flow was run for this step.
- The rollback digest, confirmed running on both roles before promotion, is `sha256:43bf5db8e5c5d5fb1b135177450fd0456e3ac57c9c9c0285a988caac01fa810a` (promotion `778f5c7`). The release retains the configurable defaults of **7 days idle / 30 days absolute**. Connected refresh state is dormant in this phase; no refresh records are expected. The Cloud Redis exporter reported approximately 1.16 MB used of 201.33 MB configured, a point-in-time baseline rather than a load estimate. The existing no-eviction policy remains unchanged.

## Approved Hibi activation and APK install — December 7, 2026

- Catalog commit `a84a99da7f593dfe50679a45d588449dccfbd086` adds `refresh_token` and `offline_access` only to `hibi-android`. The offline GitOps rehearsal passed. Both roles were Flux Ready at `c7bb1c3e8ac7c8aa2237bbb81e6db22ba6728163`, retained the approved issuer digest, stayed connected to Redis, and advertised refresh support. The Hibi API was unchanged and still returned `401` without authorization. Membership, issuer keys, routes, and App Link publication were untouched.
- APK source `c7bb1c3e8ac7c8aa2237bbb81e6db22ba6728163` disables debugging for the owner variant. `assemblePhoneTest` and `lintPhoneTest` passed with the production HTTPS endpoints. The signed `io.calcifer.hibi.demo.phone` APK version `0.1.2` (version code `2`) has SHA-256 `09016e9349f43332109f612b50a5a60680a4baca7c0d144d31cc295f76cddccc`. Its signing certificate matched both the installed v1 APK and the published Digital Asset Links statement.
- Installed v2 in place on the authorized Samsung SM-A546B (Android 16) without uninstalling or clearing app data. The installed APK hash matched. Android re-verified `hibi.calcifer.tech` and the bare HTTPS callback resolved to `HibiCallbackActivity` with normal default-handler resolution; no verification or user setting override was applied.

## Owner smoke and rollback

- **Passed (owner-reported):** one sign-in with offline approval, protected time, process termination, reopening without browser sign-in, and protected time again. The owner requested a visual update to the consent page; no functional issue was reported.
- For rollback, disable the Hibi opt-in before or with restoring the prior compatible issuer and use the owner-signed higher-version app build only if the APK also needs rollback. No membership, API, App Link, or shared Redis reset is in scope.
