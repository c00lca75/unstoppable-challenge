# Frost Wallet — Known Limitations (final state)

**Snapshot:** 2026-12-19 **22:15** (+05). This replaces the 21:38 list. The code changed
substantially; several earlier limitations are now fixed **in source**, but the checked-in
bindings/`.so`/APK are stale and **no build or test was run**. "Fixed" below means the source
implements the property; it does not mean executed or present in the current APK.

---

## 1. Fixed since the 21:38 snapshot (source-level)

| Old ID | Was | Now |
|---|---|---|
| L-1 (main) | blind signing on the distributed path | the main initiator uses `distributedSignStartPczt`; the request carries the PCZT; the signer inspects it, and `commit` checks the approved intent and package message before consuming nonces. The request payload is encrypted (`seal_request_blob`). Test exists, not run. |
| L-5 | review screen used UI globals / wrong address | `inspectedProposalOrRefuse` is a hard gate for local and distributed signing; `vaultAddressForInspection` prefers the raw Orchard address; the signer review screen shows the parsed intent. |
| L-6 | no approval binding / replay guard | `SigningApprovals` (single-use, 5 min) + `RequestStore` request/session burn + commit re-inspection; `mark_committed`/`mark_rejected` erase the PCZT; `sweep` after 24 h. |
| L-10 | Keystore loss silent | `Store.load` no longer decrypts; `KeystorePolicy` + `authorizeSecrets` report the failure; shares are not deleted. |
| L-11 (partial) | no auth gate | API 30+ auth-bound Keystore key + `BiometricPrompt`; legacy seal retired after a proven protected unlock. API 24–29 remains app-level; see L-11 below. |
| L-23 | participant id path traversal | `requireSafeId` (`[0-9A-Za-z_-]{1,16}`). The slot is still trusted from the JSON rather than derived from the share. |
| L-51 | local signing fail-open | `inspectedProposalOrRefuse` returns null and both local/distributed paths stop; no fallback. |
| L-52 | real send used legacy blind initiator | main send uses `distributedSignStartPczt`; legacy is diagnostics-only and incompatible. Artifact still stale. |
| L-53 | no invite/roster creator | `dkgRunAuthenticatedBootstrap` builds the roster from signed hellos; `rosterAdopt` adopts existing vaults; no invite creator is needed for the app flow. |
| L-61 | PCZT in clear through the relay | main request payload is XChaCha20-Poly1305 under the room key; the relay sees only the wrapper + ciphertext (plus reject reasons/sizes/timing). Legacy/custom clear requests are still accepted for compatibility. |
| L-3 (default) | default create kept two shares on one device | `showCreate` now defaults to **one** share (`isChecked=false`); the dev option keeps a second and is labelled DEV ONLY. A device with ≥ threshold shares still signs alone (warned, not prevented). |

---

## 2. Still current

### Critical / High

| ID | Limitation | Effect | Evidence | Mitigation |
|---|---|---|---|---|
| L-2 | **Slot allocation is trust-on-first-use.** The roster binds a slot to an identity, but the first valid identity that answers gets the slot; one person with two identities/devices can hold two slots. The bootstrap **auto-confirms** the roster hash (`RosterAdoptions.state.confirm`), so the out-of-band comparison can be skipped. | An attacker with the passphrase who joins first can take enough slots to reach the threshold. | `dkg_run_authenticated_bootstrap` (`distributed.rs:2201-2324`); `MainActivity.kt:2913-2919`; `Roster.kt` `AdoptionConfirmation` | Remove auto-confirm; require explicit fingerprint comparison; show a blocking warning. **Not prevented.** |
| L-4 | **Weak room passphrase + public room id.** `room_id = Argon2id(passphrase, fixed salt)[0..16]` is public and a verifier; the app enforces only `length >= 8`. | Offline cracking → join a new ceremony; impersonation. | `distributed.rs:45-60`; `MainActivity.kt:2851` | PAKE or random ≥128-bit room code. **Absent.** |
| L-1r | **Legacy signer has no user review.** `distributed_sign_participate` now inspects the PCZT and checks message/alpha/slot, but it signs automatically with no review screen. The legacy **initiator** still sends no PCZT, so the legacy pair is incompatible; the diagnostics dialog still says "blind signer". | A custom peer that sends a clear PCZT can obtain a signature share without the user seeing the transaction. The shipped legacy path is dead rather than safe. | `distributed.rs:584-623, 661-671, 767-859`; `MainActivity.kt:3514-3561` | Remove the legacy path from diagnostics; do not accept clear requests; route everything through `peek/commit`. |
| L-11 | **OS enforcement is conditional.** The auth-bound key is API 30+; the non-auth legacy copy remains until a proven protected unlock deletes it. On API 24–29 the gate is app-level. No StrongBox/attestation. | Before retirement (and always on API 24–29) code with app-sandbox access can bypass the OS auth gate. | `AuthSealer.kt:46-109`; `Store.kt:228-239, 263-273`; `MainActivity.kt:4000-4027` | Retire immediately/after first unlock; require StrongBox; document API 24–29. |
| L-9 | **No executed verification.** 84 Rust tests and 71 Android JVM tests exist, but **none were run**; no instrumentation; no independent audit; no reproducible build; the new FFI is not in the checked-in `.so`/bindings/APK. | The new source is unverified and the demo APK cannot use it. | `frost-core/tests`, `android/app/src/test`; artifact mtimes 20:19/20:24/20:25 | Run all tests; rebuild bindings/.so/APK; add instrumentation; external audit. |

### Medium

| ID | Limitation | Effect | Evidence |
|---|---|---|---|
| L-12 | Wallet DB plaintext (notes/history/memos/UFVK). | Viewing data on device theft. | `Store.kt` (`wallet.db`) |
| L-14 | Restore ignores the stored birthday; `wallet_import_vault` uses `tip-20`; no rescan UI. | A funded restored vault can show 0 balance. | `wallet_api.rs:229-261`; `MainActivity` restore/sync |
| L-15 | A backup file is a trust anchor; `importPackage` does not check share↔account `ak`. | A mismatched/malicious backup imports silently; DoS/social engineering. | `Store.kt` import |
| L-16 | Deterministic UFVK from `ak` + public room id for distributed vaults. | Anyone with `ak` + room id can rebuild the viewing key; no view-key rotation. | `vault.rs:49-71`; `distributed.rs` |
| L-17 | No transaction-height/expiry binding; only a 24 h storage TTL for the PCZT. | A relay can replay a never-seen old request until the payload is swept; no expiry at the transaction level. | `request_guard.rs:38, 285-315`; `SignRequest` has no expiry |
| L-20 | Invoice "paid" is a heuristic (first incoming ≥ amount after tip). | Unrelated deposits mark invoices paid. | `MainActivity` invoice matching |
| L-21 | Duplicate UFVK import/account; `wallet_status` sums accounts; spend uses the first. | Displayed balance can double. | `wallet_api.rs:201-288, 404-414, 512-516` |
| L-22 | `share_import` length arithmetic unchecked. | 32-bit overflow/panic. | `wallet_api.rs:810-820` |
| L-24 | No policy limits/allowlist/velocity/new-recipient interstitial. | Nothing slows a compromised initiator or a mistake. | no code |
| L-25 | Core accepts multiple own spends with one shared alpha; Android `SigningPreconditions` refuses >1. | Functional: a multi-note send must be split or fails on Android. | `intent.rs:242-250`; `SigningPreconditions.kt:35-40` |
| L-26 | Anchor height, lock_time/expiry are not shown/checked. | A signed tx may fail later; no "expires at height" warning. | `intent.rs` |
| L-28 | Wallet layer assumes one account but supports many. | Wrong account spend; mixed balance. | `wallet_api.rs` |
| L-29 | `parse_zec` uses `f64`; "Use maximum" subtracts a fixed 10,000 zat. | Rounding/fee mismatch; proposal may fail. | `wallet_api.rs:840-851`; `MainActivity` |
| L-30 | `forgetAll` leaves `invoices`, `relay`, `fiat_currency`, rate cache. | Incomplete wipe. | `Store.kt` forgetAll |
| L-31 | Debug APK no `FLAG_SECURE`; Diagnostics shows the FVK. | Screenshots/ADB of view data. | `MainActivity`; `DiagnosticsActivity` |
| L-32 | No certificate pinning; CoinGecko call leaks IP + Zcash interest. | Standard TLS/public-API metadata. | `wallet_api.rs`; `MainActivity` |
| L-34 | One vault per device; `importPackage` refuses a different FVK. | Operational limitation. | `Store.kt` |
| L-35 | No scoped/expiring auditor view key; FVK is all-or-nothing. | Sharing a view key shares everything forever. | no code |
| L-37 | No device attestation/relay client auth. | A cloned/extra participant is detectable only via roster/fingerprints. | `relay.rs` |
| L-38 | Relay rooms in-memory; restart loses rooms and resets `seq`. | In-flight ceremony fails. | `relay.rs` |
| L-39 | `run_dkg` in-process DKG is still exported and used by the **local** Create flow (not the distributed one); it ignores its `identifiers` argument. | The local vault is not distributed; all shares exist in one process (only one saved by default, receive-only). | `uniffi_api.rs:169-184`; `MainActivity.kt:736` |
| L-40 | Distributed send uses the relay URL from prefs. | A changed pref silently changes the relay. | `MainActivity` |
| L-43 | The crash-safe nonce store (`nonces.rs`) is test-only; the app relies on memory-only nonces + the `Signer` state. | Safe today; not covered by the store's restart test on the app path. | `nonces.rs` |
| L-44 | No rate limit on backup import (Argon2 on device). | Local DoS. | `Store.kt` import |
| L-45 | Fixed Argon2 parameters; no calibration/version field. | Weak on low-end devices; migration ambiguity. | `wallet_api.rs:726-735` |
| L-47 | No StrongBox/`setUnlockedDeviceRequired`; hardware backing unverified. | Software-only key possible; usable while unlocked. | `AuthSealer.kt` |
| L-48 | Debug APK is debuggable and distributed. | `run-as`/ADB reach the app UID. | artifact |
| L-49 | Identity seed plaintext 0600, not Keystore-wrapped. | Identity theft → roster/invite/envelope impersonation. | `identity.rs:180-249` |
| L-50 | Request-store PCZT is plaintext until commit/reject/24 h; file permissions not explicit. | Transaction/view data at rest on the signer. | `request_guard.rs:153-205, 240-315` |
| L-55 | Change classification recognizes only one external address; every action output is a payment for `single_payment`. Internal-scope change/padding may make a real PCZT unsignable or misstate the amount. | Functional/fail-closed; no real-PCZT change test. | `intent.rs:206-233, 515` |
| L-57 | Roster JSON is local, plaintext, unsigned/unanchored. | Local tamper limited by the share binding; no cross-device transcript comparison. | `roster.rs:400-430` |
| L-58 | The session is burned before the share is sent. | A network failure after burn prevents retrying the same session; a new PCZT/alpha is needed. | `distributed.rs:1822` |
| L-59 | Relay no TLS/auth/rate/expiry; 100k × 1 MiB; client `read_line` unbounded. | DoS/metadata. | `relay.rs`; `distributed.rs` |
| L-60 | Tests exist but were not executed. | Unverified source. | tests |
| L-63 | **Initiator-side failed requests are not cleaned.** `distributed_sign_start_pczt` calls `store.claim` before signalling; on timeout/reject it returns without `mark_rejected`/erase, and `sweep` runs only in `distributed_sign_peek` (the signer). | A failed initiator leaves the plaintext PCZT in its request store indefinitely. | `distributed.rs:1940-2080`; `request_guard.rs:285` |

### Low / operational

- L-18: remote shares are verified inside `aggregate`, not attributed early on the initiator.
- L-19: the Android initiator still refuses >1 spend (stricter than the core).
- L-27: `split_sign.rs` trusted-dealer path is `pub` in the crate (not FFI); must never be
  exposed.
- L-33: testnet only (`Network::TestNetwork`).
- L-36: no PQ layer on the wallet path (project-level).
- L-41: `sreq.initiator` is checked in the new flow; the legacy path does not authenticate it.
- L-42: package message is checked in the new commit and the legacy participant; no user review
  on the legacy path.
- L-46: the FROST/PCZT integration has no independent audit.
- L-62: no transaction-height expiry (see L-17).

---

## 3. What is not a limitation (verified real)

- FROST threshold signing 2-of-3 / 3-of-5 (tests exist; not run for this review).
- One-shot nonces (`Signer` state machine; `signing_security.rs`).
- `rk = ak + alpha·G` checks; per-share verify; final verify; PCZT signer/extractor.
- Real Halo2 proofs and the official extractor.
- Per-recipient encrypted DKG `p2`; sealed peer keys.
- Encrypted signing-request payload (main path) with request-id/room AAD; privacy tests exist.
- Request/session burn + PCZT erase + 24 h sweep; tests exist.
- Signed roster hellos, duplicate slot/identity rejection, roster adoption with immutable
  existing bindings; tests exist.
- Keystore auth-bound key + biometric prompt; legacy seal retirement after a proven unlock.
- Roles are honest app policy (any M shares can still sign).
- No secret is written to the signing log (only sighash/txid prefixes).

---

## 4. Honesty checklist for a demo

1. "This is a testnet prototype; no external audit; 84 Rust + 71 JVM tests exist but were not
   run for this review."
2. "The source now has a review-first signer, encrypted requests and an authenticated roster,
   but the checked-in APK/bindings/.so are stale; the new flow is not in the demo APK until a
   rebuild."
3. "Roster slot allocation is social/trust-on-first-use; the bootstrap auto-confirms the roster,
   so compare fingerprints. One person can still hold two slots."
4. "OS-enforced auth is true only on API 30+ and only after the legacy non-auth seal has been
   retired; on API 24–29 the prompt is app-level."
5. "A device holding ≥ threshold shares can sign alone; the app warns but does not prevent it.
   The default local create keeps one share (receive-only); the dev option keeps two."
6. "The relay sees metadata, ciphertext, reject reasons, sizes and timing; it does not see the
   transaction in the main request path."
7. "The core supports multiple same-alpha spends; the Android initiator currently refuses more
   than one."
8. "The identity seed is a plaintext 0600 file; the wallet DB and request-store PCZT are
   plaintext at rest."
9. "There is no reshare/social recovery; losing enough shares loses the funds; restoring ignores
   the stored birthday."
