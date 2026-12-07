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

## Pending operator approvals

No candidate was published, no production configuration was changed, and no production APK was signed, distributed, or exercised. The candidate has configurable defaults of **7 days idle** and **30 days absolute** for refresh sessions; confirm those values and the expected Redis retention against the existing no-eviction configuration before promotion. Both checked-in overlays pin the prior issuer at `sha256:43bf5db8e5c5d5fb1b135177450fd0456e3ac57c9c9c0285a988caac01fa810a` (`778f5c7`); confirm the actual rollback revision during the approval preflight.

First publish and promote the verified issuer artifact symmetrically with refresh still disabled, and verify both roles. Then obtain approval to enable Hibi only, and separately approve the signed APK update to the owner device. For rollback, disable the Hibi opt-in before or with restoring the prior compatible issuer and use the owner-signed higher-version app build only if the APK also needs rollback. No membership, API, App Link, or shared Redis reset is in scope. The owner verifies one sign-in, protected time, process termination and reopening with no browser, and protected time again; record the outcome only.
