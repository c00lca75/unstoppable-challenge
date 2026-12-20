# Status — 2026-12-20

This file records what is actually verified, what is partial, and what is only implemented in source. It is updated at the end of each work session.

Legend: **VERIFIED** — executed and observed; **PARTIAL** — built or partly exercised; **NOT VERIFIED** — source only; **NOT DONE** — absent.

## Builds and tests (executed today)

| Check | Result |
|---|---|
| `cargo build --features wallet` | VERIFIED — builds |
| `cargo test --features wallet` | VERIFIED — **84 passed, 0 failed** |
| UniFFI bindings regenerated from the built library | VERIFIED — new records/functions present |
| Native library for the emulator (`build_native.sh`, x86_64) | VERIFIED |
| Android `assembleDebug` | VERIFIED — APK produced |
| Android `testDebugUnitTest` | VERIFIED — **75 passed, 0 failed** |
| Relay built and listening on `0.0.0.0:9735` | VERIFIED |

### Defects found and fixed during validation

1. `intent.rs` summary format string had a missing placeholder (compile error) — fixed.
2. Two tests in `signing_security.rs` built a 2-of-3 signing package with one commitment, so the "mismatch refused" case could pass for the wrong reason. Both now build a valid two-commitment package; the mismatch and cross-session refusals are real.

## Security foundation (implemented, now compiling and tested)

| Item | Status |
|---|---|
| PCZT inspection: outputs, amounts, fee, memo, change, unknown outputs | VERIFIED by unit tests; real-wallet PCZT review is PARTIAL |
| Package message equals inspected sighash | VERIFIED by test |
| Request/session replay guard, burn before publishing a share | VERIFIED by tests |
| Request payload encrypted with the room key | VERIFIED by tests |
| Request-store erasure on commit/reject, 24 h sweep | VERIFIED by tests |
| Ed25519 device identity, envelopes, fingerprints | VERIFIED by tests |
| Roster bootstrap and adoption, duplicate-slot/identity refusal | VERIFIED by tests |
| Android review screen + Approve/Reject, single-use approval | VERIFIED by JVM tests |
| Auth-bound Keystore key and biometric/device-credential gate | PARTIAL — compiles; device run in progress |
| Legacy non-auth seal retirement after a proven protected unlock | PARTIAL — source only |
| Roles as application policy, auditor cannot sign | VERIFIED by JVM tests |

## Device validation (in progress)

| Step | Status |
|---|---|
| Two API 34 emulators booted, PIN set, APK installed | VERIFIED |
| Existing funded 2-of-3 vault found on the emulators (shares 01 and 02) | VERIFIED |
| Roster adoption on the existing vault | PARTIAL — started, not completed |
| Fresh bootstrap DKG on two devices | NOT VERIFIED in this session |
| Full send: invoice → PCZT → review → approve → threshold sign → broadcast → confirmation | NOT VERIFIED in this session (an earlier session broadcast and mined a testnet tx; it has not been repeated after the security changes) |

## Session 2 — 2026-12-19 (evening)

| Check | Result |
|---|---|
| Fresh clone: `cargo test --features wallet --no-fail-fast` | VERIFIED — **84 passed, 0 failed** (after the fixture-path fix below) |
| Android Kotlin sources in the repository | **NOT PRESENT** — `.gitignore` had `wallet/`, which matched `android/app/src/main/java/io/frostun/wallet/`. Fixed (`/wallet/`, `frost-core/wallet/`); the sources must be re-added from the working copy (`git add android/app/src`). |
| Design system (`docs/design/DESIGN_SYSTEM.md`) | Tokens, Geist/Geist Mono, drawables, `Theme.FrostWallet` restyled; `ui/FrostUi.kt` + `ui/FrostFormat.kt` |
| `aapt2 link` of `res/` against Material 1.12 / AppCompat 1.7 | VERIFIED |
| `FrostUi.kt`, `FrostFormat.kt` compiled against Android 14 + androidx.core | VERIFIED (kotlinc, no Gradle/SDK here) |
| `FrostFormatTest` (8 JVM tests) | VERIFIED — 8 passed |
| `MainActivity` moved to the new components | DONE for every screen: home, Send (live checks, disabled button with the reason), Receive and Invoice (QR tile, whole address, ZIP-321 link), onboarding, distributed setup and co-signing, the signer's and the sender's review (`ReviewScreen` via `SignerReviewMapping`), the sender's progress (`ProgressScreen`), the signer's results, History and the transaction, Settings, Participants, Roles and audit, Signing, Device identities, How the vault works, the busy overlay and Diagnostics. Every dialog is a bottom sheet (`ui/FrostSheet.kt`), every notice a pill instead of a platform toast. Dark and light themes, chosen in Settings → Appearance (dark by default). Signing, proving, broadcast, roster and authorization calls unchanged; the unreachable legacy blind-signer wrapper was removed |
| Gradle (8.7, AGP 8.5.2, SDK 34, JDK 21): `assembleDebug testDebugUnitTest lintDebug` | VERIFIED — build successful, **101 unit tests passed**, lint **0 errors** (NewApi in the generated UniFFI binding is excluded in `app/lint.xml`: it picks `java.lang.ref.Cleaner` only after a runtime check). The APK holds no `libfrost_core_prototype.so`, because `build_native.sh` (cargo-ndk) was not run, so it is not a runnable wallet yet |
| Real phone or emulator | NOT RUN in that session — run on 2026-12-20, see Session 3 |
| Kotlin sources + R compiled (kotlinc 2.0.21 against Android 14, AppCompat 1.7, Material 1.12) | VERIFIED — no Gradle/SDK here; Gradle `assembleDebug` not run in this session |
| JVM tests (all 13 files, incl. `SignerReviewMappingTest`, `AppearanceTest`) | VERIFIED — **101 passed** (kotlinc + JUnit, and again through Gradle) |
| Screens rendered with Robolectric native graphics | VERIFIED visually: home, welcome, settings, send (filled, over balance, invalid address; checks through the real Rust core), receive, invoice (form, created), set up on this phone, restore view-only, set up across phones, co-sign, review (clean, warning, refused, cannot decode), progress (waiting, ready, sent, failed), signer signed and refused, history (with rows, empty), transaction, participants, roles, signing, device identities, how the vault works, sheets (delete, export, role, address), busy overlay, notice pill, diagnostics, and the light theme (home, send, review, receive, settings, delete sheet) — 41 in `docs/design/screenshots/` |

Defect fixed: 12 Rust tests read fixtures from `/home/cabbit/...`; they now use `CARGO_MANIFEST_DIR/../<file>` (the `.bin` fixtures are in the repo root), and `ZKF_*` overrides still work. `route_b_verify` failed on a clean checkout before this. `route_d` also overwrote the checked-in `route-d-tx.bin` (whose txid `route_b_verify` pins) with a freshly proven transaction; it now writes to `CARGO_TARGET_TMPDIR`.

## Session 3 — 2026-12-20 (Fold design on an emulator)

| Check | Result |
|---|---|
| Rust core for Android: `ABIS=x86_64 bash android/build_native.sh` (cargo-ndk 4.1.2, NDK 26.3) | VERIFIED — `libfrost_core_prototype.so` (x86_64) built into `jniLibs/` (git-ignored) and packed into the APK |
| Gradle `assembleDebug testDebugUnitTest lintDebug` | VERIFIED — build successful, **112 unit tests passed** (new: `NetworkErrorsTest`, roster checks in `SigningPreconditionsTest`), lint **0 errors** |
| Robolectric renders (`docs/design/screenshots/`) | VERIFIED — 12 render tests pass; the delete sheet re-rendered with its new title |
| Android 11 emulator (x86_64, Pixel 5 profile, software rendering), PIN set | VERIFIED — APK installed and run |
| "Set up on this phone": DKG in Rust, share sealed behind the device lock | VERIFIED after the fix below — system PIN prompt shown, Settings reports "device-lock bound Keystore key" |
| Diagnostics on the device: 2-of-3 DKG, Orchard view, RedPallas threshold signature | VERIFIED — `RESULT: PASS` |
| Dark and light themes on the device, switch in Settings → Appearance | VERIFIED — screens recreated in the new theme, status and navigation bar icons follow it |
| Sync with testnet lightwalletd | VERIFIED — through a local h2c→TLS gRPC bridge on the host (the emulator has no direct route out of this environment), set as the server in Settings: import, sync to tip 4 764 799, address, balance 0, invoice |
| Set up across phones (roster-bound bootstrap DKG over `zkf-relay`) | VERIFIED — emulator as slot 01, slots 02 and 03 run by the Rust core on the host; one group key on all three, share sealed behind the device lock, roster on the phone shows the host identities |
| Payment signed between phones | VERIFIED after the fixes below — participant 02 on the host built a PCZT with the wallet's builder spending a made-up note of the vault (no testnet funds) and started a session; the emulator decoded it (recipient, 0.25 ZEC, memo, fee, change), Approve and sign with the device lock, 2-of-3 RedPallas signature aggregated and verified under `rk` on the host. A second request rejected on the emulator; the host stopped with "slot 1 rejected". Not broadcast (the note is not on chain) |
| Sender's own review and progress on the device | VERIFIED with a made-up note — review, ask co-signers, 2-of-3 signature over the relay, Halo 2 proof on the emulator, broadcast refused by testnet (shown in plain words). Open: a grey layer covers the progress while waiting for co-signers |
| Screenshots from the device | 31 in `docs/design/screenshots/device-*.png`, listed in `DESIGN_SYSTEM.md` → "On an emulator" |

Defects found on the emulator and fixed:

- Roster-bound signing was always refused on the phone that starts it: the check read the
  `adopted` list of `roster_state`, which only names slots bound by that call and is empty on a
  plain read. It now uses the joined slots and also checks that this phone's slot is bound to
  its own identity (`RosterSummary.joined`, `SigningPreconditionsTest`).
- A refused broadcast showed lightwalletd's raw error; it is now a plain sentence
  (`NetworkErrors`, with tests). The progress no longer shows "to ·" without an address, the
  approvals step says "Approved by 2 signers" instead of "2 of 2" on a 2-of-3 vault, and the
  roster refusal points at the real menu (Settings → Device identities and roster).

- **Every prompt that unlocks the share-sealing key failed.** `BiometricGate` asked for
  `BIOMETRIC_WEAK | DEVICE_CREDENTIAL` together with a `CryptoObject`; AndroidX refuses that
  ("Crypto-based authentication is not supported for Class 2 (Weak) biometrics"), so a new vault
  could only be saved under the legacy seal. Prompts with a key now ask for
  `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` (strong only below API 30), matching the key itself;
  prompts without a key are unchanged. `BiometricGate.authenticatorsFor` + `BiometricGateTest`.
- A vault made offline has no unified address until the first sync: Home, Receive and Invoice
  showed blank space, and Copy/Share handed out an empty string. They now explain that the
  address comes with the first sync and offer Sync now.
- The tab bar's shadow was clipped to its container's padding (square grey corners on the light
  theme). Fixed with `clipToPadding = false` and a 3 dp elevation.
- The manual Sync, key ceremony and legacy DKG sheets showed raw core errors ("transport
  error"); they now go through the same plain-language mapping as the other error sheets.
- After a dark/light switch Settings reopened at the top; it now keeps its scroll position.
- The delete sheet said "Delete wallet?" under a "Delete the vault" button; it now says
  "Delete the vault?".
- **Distributed setup, roster adoption and PCZT signing were unreachable from the app.**
  `SecurityBridge` found the generated UniFFI functions by exact JVM name, but Kotlin mangles
  functions with unsigned parameters (`dkgRunAuthenticatedBootstrap-d8ESq_o`), so the app
  reported "Roster-bound DKG unavailable". It now accepts the mangled form;
  `SecurityBridgeLookupTest` checks every roster-bound call against the compiled bindings
  (fails without the fix).
- **Every roster exchange ran to its timeout (Rust core).** `collect_roster_hellos` was asked
  for `max_signers` hellos from the other devices, which can only send `max_signers - 1`; the
  adoption quorum had the same off-by-one. The bootstrap test now asserts it ends early
  (41 s → 2 s); `cargo test --features wallet`: all pass.
- A successful manual sync left the previous "Sync error" line; the relay-timeout message
  said "second participant" in any vault size.
- **No payment could be signed between phones (Rust core).** `inspect_pczt` read each output
  back by passing the PCZT's `ock` (an outgoing *cipher* key) where an outgoing *viewing* key
  belongs, and the wallet's builder leaves `ock` empty anyway; every output with a value was
  "encrypted under an unknown outgoing viewing key", so the initiator refused to start and a
  signer refused to sign. Outputs are now recovered from `ock` correctly when it is there and
  otherwise with the vault's external and internal OVKs, derived by each device from its own
  share and room (`inspect_pczt_for_vault`, used by the start, peek and commit paths and by the
  app's own review, which now passes the full viewing key). Change to the vault's internal
  address counts as change. `tests/pczt_output_recovery.rs` builds PCZTs with the builder.
- **The initiator aborted every session (Rust core).** The relay echoes a device's own messages;
  the authenticated `scommit`/`sshare` loops did not skip them and failed with "envelope claims
  an invalid sender slot". `tests/distributed_signing.rs` runs a full 2-of-3 session over a
  relay (DKG, request, review, approval, aggregate signature) and fails without the fix.
- The review on the phone listed outputs as raw text (`valueZat-s-VKNKU=…`) and could not tell
  change from payment: the bridge kept Kotlin's mangled getter names and dropped `isChange`.
  An empty memo (ZIP 302 `0xF6`) showed as "�".
- Found, not changed: from NU6.3 an Orchard bundle disables cross-address transfers, so the
  wallet pays the recipient in the Ironwood pool and its change output brings a second spend of
  the vault with its own randomizer. One FROST session signs one randomizer
  (`SECURITY_FOUNDATION.md`, limit 4), so such a payment is refused before signing; the device
  run used a NU6.2-height transaction. Signing several randomizers per session is protocol work.

## Known gaps

- **Identity is not in the share backup.** Restoring a share on a new device creates a new identity that does not match the roster slot. A re-admission flow is designed but not implemented; migration of identities is intentionally not attempted.
- **Invoice status is a heuristic** (amount and height). No memo matching from the chain, no expiry, no reorg handling, no double-payment protection.
- **One vault per install**; no reshare/repair.
- **Roles are app-level.** Any M shares can sign; this is stated in the UI and docs.
- **No external audit**, no reproducible build.
- **Relay metadata** (room, slot, request id, size, timing, reject reasons) is visible to the relay.
- The legacy non-auth seal remains until the protected key has been proven on the device.

## Next steps

1. Complete roster adoption on the funded vault and run the full two-device testnet flow; record txid and confirmation height.
2. Exercise the review screen with real PCZTs: one spend, several spends, change, memo with and without OCK, Orchard and Ironwood, a deliberately unknown output.
3. Add identity to the backup package or implement a signed re-admission flow (after a separate security analysis).
4. Invoice reconciliation: memo from the chain, expiry, reorg, double-pay guard.
5. Independent audit before any mainnet consideration.
