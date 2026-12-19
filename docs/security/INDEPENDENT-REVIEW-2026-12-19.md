# Independent Security Review — 2026-12-19 (second pass)

**Snapshot:** 2026-12-19 **21:38**, re-checked at **21:47** (+05). The two implementation agents
landed their changes **during** this review (first files at 21:25, latest at 21:43; the
raw-address fix landed at 21:42). This document supersedes the first pass. It is a read-only review: no build, tests, clippy or
fmt were run; no repository-changing git operation was run (`git status` fails because there is
no `.git`); no source file was edited.

**What changed since the first pass:** `intent.rs`, `identity.rs`, `roster.rs`,
`request_guard.rs`, authenticated DKG, review-first signer/coordinator, relay envelope
forwarding and duplicate-slot rejection (Rust); `AuthSealer`, `BiometricGate`, `SecretAccess`,
`SecurityBridge`, `TxReview`, `SigningApproval`, `Roles`, `AuditChain`, `AuditLog`, the `Store`
refactor, `MainActivity` wiring, and JVM unit tests (Android). See `SECURITY_FIXES.md` for the
item-by-item status.

---

## Final delta — 2026-12-19 22:15 (+05)

This section supersedes the 21:38 findings where they conflict; the earlier text is kept as
history. Re-read in the current sources (no build/tests run).

**Verified changes (source-level):**

| Change | Evidence | Status |
|---|---|---|
| Main DKG is roster-bound (`dkgRunAuthenticatedBootstrap`) | `MainActivity.kt:2871`; `distributed.rs:2209-2324`; `roster_hello.rs` | wired; not in the built APK |
| Existing vaults adopt a roster (`rosterAdopt`) with signed hellos, quorum, immutable bindings, fingerprint UI | `MainActivity.kt:2362, 2200`; `distributed.rs:2345-2548`; `roster.rs`; `Roster.kt` | wired |
| Main initiator uses `distributedSignStartPczt` | `MainActivity.kt:3646`; `distributed.rs:1885` | wired |
| Signer `peek`/`commit`/`reject` wired to a review screen | `MainActivity.kt:3157, 3223, 3352, 3430`; `distributed.rs:1540, 1672, 1839` | wired |
| Hard review gate for local and distributed signing | `MainActivity.kt:1654-1678, 1700, 3600` | wired |
| Signing request encrypted under the room key | `distributed.rs:1322-1477`; `tests/request_privacy.rs` | wired; tests not run |
| Request store erases PCZT on commit/reject; 24 h sweep; burn markers stay | `request_guard.rs:240-315`; `tests/signing_security.rs` | wired; tests not run |
| Core accepts multiple own spends with one shared alpha; Android refuses >1 | `intent.rs:242-250`; `SigningPreconditions.kt:35-40` | as stated |
| Legacy `distributed_sign_participate` inspects PCZT/message/alpha/slot | `distributed.rs:767-859`; `intent.rs:604` | automated only; no user review |
| Default create keeps one share; dev option keeps two; warning if ≥ threshold | `MainActivity.kt:685-707, 1088-1094` | wired |
| Legacy non-auth seal retired after a proven protected unlock | `MainActivity.kt:4000-4027`; `Store.kt:228-239` | wired |
| New tests | 84 Rust (`#[test]`) + 71 Android (`@Test`) | **none executed** |

**Corrections to the 21:38 findings:**

- **D-1** (wrong address) was fixed at 21:42; `vaultAddressForInspection` prefers
  `orchardAddressHex` (`1040-1046`).
- **D-5** (fail-open) is fixed: `inspectedProposalOrRefuse` returns null and both paths stop.
- **D-27** (PCZT in clear to the relay) is fixed for the main request: the payload is
  XChaCha20-Poly1305 under the room key; `parse_encrypted` refuses plaintext. The relay still
  sees reject reasons, sizes/timing, slots and session ids; the legacy `parse_req` accepts a
  clear PCZT for compatibility.
- **D-9/N-12** (no invite/roster creator) is fixed by the bootstrap: signed roster hellos
  replace the external invite for new vaults; `rosterAdopt` covers existing vaults.
- **D-3** (real send legacy) is fixed in source: the main send uses `distributedSignStartPczt`.
- **D-2** (stale bindings/APK) is **still true**: bindings 20:19, `.so` 20:24, APK 20:25; the
  new FFI is not in the APK. `SecurityBridge` fails closed.
- **D-23** (no Rust tests) is corrected: tests now exist (84), but **none were run**.
- **N-01** (address) fixed; **N-02** (fail-open) fixed; **N-06** (legacy seal) is now retired
  after a proven protected unlock, but remains until then and on API 24–29.
- **L-3 default** is fixed (one share by default); the dev/imported case remains warned, not
  prevented.

**New / remaining findings from the final read:**

1. **Bootstrap auto-confirm.** After `dkgRunAuthenticatedBootstrap` the app calls
   `RosterAdoptions.state.begin/confirm` immediately (`MainActivity.kt:2913-2919`), so the
   initiator can sign without the user comparing fingerprints. The `showRoster` checkbox exists,
   but the bootstrap path has already armed the confirmation. This weakens the only defense
   against trust-on-first-use slot allocation.
2. **Slot allocation remains social.** `roster_hello.rs` and the Rust doc say the cryptography
   binds a slot to an identity but does not prove "one person, one device". A passphrase holder
   with two identities can occupy two slots; the UI warns (`deviceShareWarning`) but does not
   prevent. The relay's duplicate-slot check is same-slot only.
3. **Legacy path is not a user review.** `distributed_sign_participate` now inspects the PCZT
   and checks message/alpha/slot, but signs automatically. The legacy initiator
   (`distributed_sign_start`) still sends no PCZT, so the pair is incompatible; the diagnostics
   dialog still says "blind signer" — stale.
4. **Artifact stale / no execution.** The checked-in `.so`/bindings/APK predate the new code; no
   build or tests were run. The demo APK cannot exercise the new flow.
5. **PCZT at rest.** The encrypted request fixes the relay, but the signer still stores the PCZT
   as plaintext JSON until commit/reject/24 h; file permissions are not explicit.
6. **Identity seed.** Still plaintext 0600 (`identity.rs:180-249`), not Keystore-wrapped.
7. **Change/padding classification.** `is_change` still recognizes only the caller's one
   external address (`intent.rs:515`); internal-scope change or padding actions can make
   `single_payment` fail or misstate the amount. No real-PCZT change test.
8. **No transaction expiry/height.** `RequestRecord.created_at_unix` drives the 24 h sweep only;
   there is no height/expiry binding on the request or the transaction.
9. **Post-sign check absent.** `showBroadcast` still uses UI globals; the extracted transaction
   is not decoded and compared to the intent.
10. **Keystore honesty.** "OS-enforced" is true only on API 30+ **and** after the legacy copy is
    retired; API 24–29 is app-level; `setInvalidatedByBiometricEnrollment(false)` and no
    StrongBox/attestation.
11. **No policy limits / no instrumentation / no independent audit / no reproducible build.**
12. **Multi-spend asymmetry.** The core allows multiple same-alpha spends; Android refuses >1
    (`SigningPreconditions`), so the app is stricter, not the protocol.

**Final status:** strong primitives, now mostly wired in source; the remaining security gaps are
trust-on-first-use slot allocation (made worse by auto-confirm), conditional OS enforcement,
plaintext local secrets, unverified change/padding classification, and the fact that none of it
is in the built/tested artifact. See `SECURITY_FIXES.md` for the wired/primitive/absent table.

---

**Bottom line:** the **primitives are largely real and thoughtfully designed**, but the
**end-to-end security flow is not wired or verified**:

- the app still creates vaults with the **legacy, unauthenticated in-process DKG**
  (`dkgRun`, `MainActivity.kt:2496`), so there is no roster/identity for the review-first signer;
- there is **no invite-creation FFI/UI**, so the authenticated DKG cannot be bootstrapped from
  the app;
- the real distributed send still calls the **legacy blind initiator** (`distributedSignStart`,
  `MainActivity.kt:3186`), while the new signer only accepts PCZT-bearing requests — so the
  two sides are **incompatible**;
- the native library, UniFFI bindings and APK are **stale** (20:24/20:19/20:25) relative to the
  new Rust (21:43) and Kotlin (21:42); `SecurityBridge` falls back to reflection and fails
  closed, so the review UI reports the bindings as missing;
- the review code originally passed the **unified address** where a **raw Orchard address** is
  required (fixed at 21:42 via `vaultAddressForInspection`); the local signing paths still
  **proceed** when inspection fails (fail-open);
- the auth-bound Keystore key is real, but the **legacy non-auth sealed copy is retained** and
  `unlockLegacy()` remains callable, so the OS-enforced gate has a bypass;
- no Rust tests exist for the new modules (identity, intent, roster, request guard, peek/commit),
  and no test exercises a real padded PCZT through the reviewer.

---

## 1. Snapshot facts

| Fact | Observation (21:38) |
|---|---|
| Repo | no `.git` directory (`git status` fails); review by content and mtime |
| New Rust modules | `intent.rs` (21:30), `identity.rs` (21:28), `roster.rs` (21:31), `request_guard.rs` (21:30) |
| Rust changed | `distributed.rs` (21:34, now 1767 lines), `uniffi_api.rs` (21:34), `relay.rs` (21:34), `lib.rs` (21:26), `curve.rs` (21:35), `Cargo.toml` (ed25519-dalek) |
| New Android files | `Roles`, `SigningApproval`, `TxReview`, `SecretAccess`, `AuditChain`, `AuditLog`, `BiometricGate`, `SecurityBridge`, `AuthSealer` (21:25–21:34) |
| Android changed | `Store.kt` (21:28), `MainActivity.kt` (21:33), `Localization.kt` (21:29) |
| Android tests | `app/src/test/java/io/frostun/wallet/{Roles,ApprovalState,ReviewPolicy,AuditChain,SecretAccessPolicy}Test.kt` (21:34) |
| Manifest / build | `USE_BIOMETRIC` added; `androidx.biometric:1.1.0`, `junit:4.13.2` added |
| Native artifacts | bindings 20:19, `.so` 20:24, APK 20:25 — **all predate the new code** |
| Stale UI claim | the welcome text still says "no single phone can move the money" (`MainActivity.kt:210`), and the default create still keeps two shares on one device (`MainActivity.kt:654-656`) |

Because the agents may still be writing, treat this as a **moving target**. Re-check mtimes and
re-run the negative tests in §7 before any external claim.

---

## 2. What was implemented (by area)

### 2.1 Rust core — real primitives

| Module | What it does | Evidence |
|---|---|---|
| `intent.rs` | Parses the PCZT, extracts outputs (recipient/value/memo/change), spends, fee = inputs − outputs, sighash, coin type/branch/version; canonical encoding + `SHA-256("zkf-frost-tx-intent-v2" ‖ …)`; refuses unknown/redacted outputs; deterministic session id. | `intent.rs:330-577, 162-257` |
| `identity.rs` | Ed25519 device identity (not the FROST share), domain-separated messages, signed relay envelopes, signed invites/roster digests, fingerprints; 0600 JSON file, atomic save, refuses to overwrite on generate. | `identity.rs:85-175, 216-271, 283-391` |
| `roster.rs` | Slot → identity roster, duplicate slot/identity rejection, invite validation (room/slot/identity/expiry/threshold/roster signature), transcript digest, roster hash. | `roster.rs:88-272, 276-470` |
| `request_guard.rs` | Persistent, atomic one-shot request/session guard (`peek`/`commit`/`reject`), survives restart, burns the session before the share leaves. | `request_guard.rs:96-264` |
| `distributed.rs` | `dkg_run_authenticated` (signed invite, signed `key`/`p1`/`p2`, ceremony id/roster hash, duplicate detection, transcript, roster save); `distributed_sign_peek/commit/reject/start_pczt` (PCZT in the request, signer re-inspects, intent/sighash/alpha/session checks, package message check before nonces, roster membership). | `distributed.rs:869-1160, 1264-1767` |
| `relay.rs` | Forwards `identity`/`sig`; rejects a second live connection for the same participant slot; still no TLS/rate limit/expiry. | `relay.rs:104-118, 156-181` |
| `uniffi_api.rs` | `inspect_pczt_for_signer`, `SignerTxView`, `SignRequestView`, `sign_with_alpha_checked` (refuses a package whose message differs from the approved sighash). | `uniffi_api.rs:469-486, 560-755` |

This is not cosmetic. The new signer flow, **if wired**, would close the blind-signing hole:
the request carries the PCZT, the signer derives the intent itself, refuses on any mismatch,
and the commit re-inspects the stored bytes and checks the package message before consuming
nonces.

### 2.2 Android — real pieces

| File | What it does | Evidence |
|---|---|---|
| `AuthSealer.kt` | AES-256-GCM Keystore key with `setUserAuthenticationRequired(true)` + `setUserAuthenticationParameters(0, BIOMETRIC_STRONG or DEVICE_CREDENTIAL)`; API 30+ only. | `AuthSealer.kt:46-109` |
| `BiometricGate.kt` | `BiometricPrompt` with `CryptoObject`, device-credential fallback, explicit failure paths; never "checked and ignored". | `BiometricGate.kt:81-197` |
| `SecretAccess.kt` | `KeystoreStatus` + `KeystorePolicy`: classify invalidation/lockout/no-enrollment; never deletes shares; recovery actions. | `SecretAccess.kt:38-110` |
| `Store.kt` | No decryption at `load()`; shares are decrypted on demand only after `unlockLegacy`/`unlockWithAuthCipher`; `requireSafeId` (fixes the path-traversal); auth/legacy seal modes; audit log; wipe removes both seals and the auth key. | `Store.kt:157-205, 210-273, 330-371` |
| `SecurityBridge.kt` | Reflection choke point for the review-first FFI; **fails closed** when the binding is missing; no blind fallback. | `SecurityBridge.kt:59-219` |
| `TxReview.kt` | `SignerTxViewData` + `ReviewPolicy`: refuses missing intent/ak, mainnet, blank recipient/zero amount, unknown outputs, intent mismatch; warns on high fee/long memo. | `TxReview.kt:60-168` |
| `SigningApproval.kt` | Single-use, 5-minute, memory-only approval bound to intent/recipient/amount/fee. | `SigningApproval.kt:23-90` |
| `Roles.kt` | App-level roles with an explicit disclaimer that any M shares can still sign; auditor has no signing path on this device. | `Roles.kt:12-135` |
| `AuditChain`/`AuditLog` | Local hash-chained log; explicitly not consensus/anchored. | `AuditChain.kt:5-100`; `AuditLog.kt` |
| `MainActivity` | Device auth before every share use; roles filtering; signer review screen; reject path; audit; role editor; replace/delete gated. | `MainActivity.kt:3269-3469, 2661-2930` |

Android unit tests now exist for the pure policy classes (`ReviewPolicy`, `ApprovalState`,
`Roles`, `AuditChain`, `SecretAccessPolicy`). There are **no instrumentation tests** and **no
Rust tests** for the new core.

---

## 3. What is not wired (the gap between primitives and product)

### 3.1 The app does not use the authenticated DKG

- `showDistributed` calls `dkgRun(...)` (`MainActivity.kt:2496`), the legacy path. No identity
  is generated, no roster is created, no invite is validated.
- `dkg_run_authenticated` exists (`distributed.rs:869`) but requires an `IdentityHandle` and a
  signed `Invite`; **there is no invite-creation FFI or UI** (`grep` finds no
  `create_invite`/`identityGenerate` in Kotlin).
- Consequence: vaults created in the app have **no `roster.json`**, so
  `distributed_sign_peek/commit` immediately fail with "no vault roster". The review-first
  signer cannot operate on an app-created vault.

### 3.2 The real send still uses the legacy blind initiator

`signDistributed` (`MainActivity.kt:3152-3220`) calls `distributedSignStart` with only
`(sighash, alpha)` — no PCZT. The new signer's `SignRequest::parse` requires a versioned
payload with a non-empty `pczt` (`distributed.rs:1195-1230`), so the two sides are
**incompatible**:

- review-first signer (`peek`) → `SignRequest::parse` error → "FAILED";
- legacy signer (`distributed_sign_participate`) → `parse_req` requires a `pczt` field
  (`distributed.rs:550-558`) → error;
- the legacy diagnostics test (`startDistributedSign` → `distributedSignParticipate`) is
  therefore **broken** as well; `tests/distributed.rs` still uses these functions (mtime 20:19),
  so the Rust distributed test is expected to fail (not run here).

The coordinator path that would match (`distributed_sign_start_pczt`,
`distributed.rs:1593`) is **not called by the app**.

### 3.3 The native artifacts are stale

- Kotlin bindings: 20:19; `.so`: 20:24; APK: 20:25.
- New Rust: 21:34–21:43; new Kotlin: 21:33–21:42.
- `SecurityBridge` uses reflection because `inspectPcztForSigner` / `distributedSignPeek` are
  not in the old bindings (`SecurityBridge.kt:54-57, 223-256`). It fails closed, so the UI
  shows "Signer inspection is unavailable in this build".
- `Signer.signWithAlphaChecked` is missing from the old `Signer` binding; `signShareChecked`
  returns null and the local path **falls back to `signWithAlpha`** (`MainActivity.kt:1629-1634`).
  The local path signs a PCZT the app built, so this is lower risk — but the "checked" guarantee
  is not active in the current artifact.

### 3.4 Address type in the review path (fixed at 21:42, but the fail-open remains)

`inspect_pczt_for_signer` expects `vault_address_hex` = **raw 43-byte Orchard address**
(`uniffi_api.rs:629-655`). Earlier in the review the app passed `acc.unifiedAddress` (a
`utest1…` string) at five call sites. At **21:42** the agent added
`vaultAddressForInspection()` (`MainActivity.kt:1040-1046`), which prefers
`acc.orchardAddressHex` and falls back to the UA; the call sites now use it (`1519, 1611,
2729, 3169`). That specific bug is **fixed in the source** (not built/verified).

What remains: `signProposal` (`1617-1640`) and `signDistributed` (`~3169`) still catch the
inspection error to `null` and **continue**; there is no `else error(...)`. If the inspection
fails for any reason (stale binding, malformed PCZT, unsupported address), the local path signs
without the review. That is the fail-open (D-5).

### 3.5 The legacy blind path is still exposed

- `confirmLegacyBlind` (`MainActivity.kt:3077-3095`) explicitly offers a blind signer; it calls
  `participateDistributedLegacy` → `distributed_sign_participate`.
- `parse_req`'s "closes the blind-signing hole" comment (`distributed.rs:550-556`) is **false**:
  it only checks that a `pczt` key exists. A legacy/attacker request with
  `{"message": …, "alpha": …, "pczt": "00"}` passes the check and is signed blindly. The signer
  never parses that field in `distributed_sign_participate`.
- The Rust doc comments correctly mark the legacy functions "unsafe"; the code check does not
  implement what the comment claims.

### 3.6 Auth gate bypass via the retained legacy seal

`Store.migrateToAuth` keeps `PREF_WRAP_LEGACY` on purpose (`Store.kt:263-273`), and
`Store.unlockLegacy()` is public (`Store.kt:242-246`). `handleSealError` offers it when the
auth key is unavailable (`MainActivity.kt:3384-3401`). The auth-bound key is the normal path,
but the vault remains decryptable with the **non-auth** Keystore key:

- an attacker with code execution on the device (root, debug `run-as`, modified APK) can call
  `unlockLegacy` without any biometric;
- the UI label is honest ("legacy copy kept for recovery"), but the security claim must be
  scoped: on API 30+ the OS enforces auth **only if the legacy copy is removed**.

`AuthSealer` also sets `setInvalidatedByBiometricEnrollment(false)` (deliberate, because device
credential is allowed) and does not request StrongBox / verify `KeyInfo`.

### 3.7 Data at rest added by the new code

| New data | Location | Protection | Risk |
|---|---|---|---|
| Ed25519 identity seed | `<state>/device_identity.json` | 0600 file, **plaintext hex** | not Keystore-wrapped; file theft = identity impersonation (roster/invite/envelope signing) |
| Inspected PCZT (full bytes) | `<state>/rooms/<room>/requests/<id>.json` | plaintext JSON | contains FVK/witnesses/note data; retained after commit/reject; no expiry/cleanup |
| Roster (identities, ak, address, verifying shares) | `<state>/rooms/<room>/roster.json` | plaintext, atomic write | public data; local tampering is limited by the share binding, but it is not anchored |
| Audit log | `wallet/audit.log` | plaintext hash chain | local tamper-evident only; an attacker who can write can recompute the chain |

`RequestStore` file permissions are not set explicitly (unlike the identity's 0600); on Android
the app umask is usually 0077, but this is an assumption, not code.

### 3.8 The PCZT crosses the relay in clear

`SignRequest::payload` (`distributed.rs:1178-1193`) puts `hex(pczt)` in the envelope payload;
`send_envelope` (`171-181`) forwards it as-is. The envelope is **signed, not encrypted**, so the
untrusted relay sees the full PCZT (outputs, amounts, memos, nullifiers, embedded FVK/
witnesses). This is worse than the legacy request (only sighash/alpha) and contradicts the
"relay sees no user data" boundary. The request must be encrypted to the signer (the DKG already
has X25519 keys) or sent peer-to-peer; a signature is not confidentiality. The relay still
cannot sign, so this is a privacy breach, not fund theft.

---

## 4. Real defects (not fixed by me)

| # | Defect | Where | Impact |
|---|---|---|---|
| D-1 | ~~`unifiedAddress` passed as the raw Orchard address~~ **Fixed at 21:42** via `vaultAddressForInspection` | `MainActivity.kt:1040-1046, 1519, 1611, 2729, 3169` | the address type is now correct; the **fail-open** when inspection returns null remains (D-5) |
| D-2 | Stale bindings/`.so`/APK | 20:19/20:24/20:25 vs 21:43 | review-first feature unavailable; `signWithAlphaChecked` falls back to unchecked |
| D-3 | Real send uses legacy `distributedSignStart` (no PCZT) | `MainActivity.kt:3186` | incompatible with both signer paths; distributed send does not complete |
| D-4 | `parse_req` only checks the presence of `pczt` | `distributed.rs:550-558` | a dummy field still yields a blind signature; legacy blind UI exposed |
| D-5 | `signProposal`/`signDistributed` continue when `inspect` returns null | `MainActivity.kt:1617-1640` (and the distributed equivalent) | the claimed "hard refusal" is not enforced |
| D-6 | Legacy non-auth seal retained; `unlockLegacy` callable | `Store.kt:242-273`; `MainActivity.kt:3384-3401` | OS auth gate can be bypassed |
| D-7 | Identity seed and full PCZT stored plaintext | `identity.rs:216-249`; `request_guard.rs:153-205` | identity impersonation / viewing-data leak on file access |
| D-8 | Intent change detection uses one external address; every action's output is a "payment" | `intent.rs:502-511, 206-233` | with internal-scope change or padding/dummy actions, `single_payment` fails or the amount is wrong; likely unsignable for standard PCZTs (no real-PCZT test) |
| D-9 | No invite creation FFI/UI; app uses `dkgRun` | `MainActivity.kt:2496`; `roster.rs` has no creator | authenticated DKG unreachable; S2 unchanged in the app |
| D-10 | No fingerprint/roster confirmation in the UI | no identity UI | a malicious inviter can put two attacker identities in the roster; the honest joiner must compare out of band, but has no screen for it |
| D-11 | `distributed_sign_commit` burns the session before sending the share | `distributed.rs:1532-1543` | a network failure after burn makes the same session unusable; a new PCZT/alpha is needed (availability, fail closed) |
| D-12 | `SignerTxView`/`SignRequestView` reflection is fragile; `describe()` strings are untyped | `SecurityBridge.kt:268-353` | mapping drift defaults to zeros → `ReviewPolicy` refuses (fail closed), but the UI may be wrong; no typed contract until bindings are regenerated |
| D-13 | `forgetAll` still leaves `invoices`, `relay`, `fiat_currency`, rate cache | `Store.kt:330-351` | incomplete wipe |
| D-14 | `saveShare` uses `writeText` (non-atomic) | `Store.kt:187-191` | crash can truncate a share; next read fails |
| D-15 | `importPackage` does not check share group key vs account `ak`; `saveShare` overwrites | `Store.kt:300-317` | a mismatched/malicious backup imports silently (signing then fails); DoS |
| D-16 | `share_import` length arithmetic unchecked | `wallet_api.rs:810-820` | 32-bit overflow/panic |
| D-17 | Welcome/how-it-works still overclaim; default `keepCosigner=true` | `MainActivity.kt:210, 654-656, 2360-2361` | one phone can hold two shares while the UI says it cannot; "one per participant" false |
| D-18 | Debug APK has no `FLAG_SECURE` | `MainActivity.kt:120-127` | screenshots/ADB of view data |
| D-19 | `AuthSealer` API 30+ only; device-credential + `CryptoObject` combination not verified; no StrongBox | `AuthSealer.kt:37-76` | API 24–29 falls back to the weaker legacy seal; some devices may refuse the prompt (fail closed) |
| D-20 | Relay has no TLS/auth/rate limit/expiry; 100k messages × 1 MiB; client `read_line` unbounded | `relay.rs`; `distributed.rs:100` | metadata/DoS |
| D-21 | Relay duplicate-slot check is per participant number only | `relay.rs:104-118` | one party can still occupy slots 2 and 3 with different identities; the roster is the defense, not the relay |
| D-22 | `intent.rs` `summary`/view includes raw recipients; not a defect, but the signer device sees the full transaction | `intent.rs`; `distributed.rs:1240` | privacy trade-off of sending the PCZT; must be documented |
| D-23 | No Rust tests for `identity`, `intent`, `roster`, `request_guard`, `dkg_run_authenticated`, `peek/commit` | `frost-core/tests` (unchanged) | unverified core |
| D-24 | `distributed.rs` still contains legacy `dkg_run`/`distributed_sign_start`/`participate` | `distributed.rs:358, 573, 689` | the unsafe path remains reachable and is used by the app/diagnostics |
| D-25 | `Roster::save` local file is not signed/anchored | `roster.rs:400-422` | local tamper (limited by share binding); no cross-device transcript comparison |
| D-26 | `distributed_sign_peek` requires exactly one `ours` spend (`single_alpha`) | `distributed.rs:1347-1352` | a multi-spend PCZT cannot be signed in one session; the app must split per spend |
| D-27 | The review-first request sends the **full PCZT in clear through the relay** (`SignRequest::payload` → signed, not encrypted) | `distributed.rs:1178-1193, 171-181` | the relay sees outputs/amounts/memos/nullifiers/embedded FVK; privacy regression vs the legacy sighash/alpha request; no signing ability |

---

## 5. Overclaims and discrepancies

| # | Claim | Location | Reality |
|---|---|---|---|
| O-1 | "Review-first signer: this device receives the PCZT, inspects it locally … and asks you to approve or reject." | `MainActivity.kt:2520-2527` | The app uses legacy `dkgRun` (no roster); `peek` fails; bindings are stale; the real send uses the legacy initiator. The flow is **not reachable**. |
| O-2 | "This closes the blind-signing hole for the legacy entry point too." | `distributed.rs:550-556` | False: only the presence of a `pczt` key is checked; the legacy signer never parses it; a dummy field yields a blind signature; the legacy blind UI is still exposed. |
| O-3 | "The hard refusal is enforced again inside `signProposal` and by Rust." | `MainActivity.kt:1524-1528` | `signProposal` continues when inspection returns null; `signWithAlphaChecked` is absent in the current binding and falls back to unchecked. |
| O-4 | "OS — not only the UI — refuses to release it without biometrics." | `AuthSealer.kt:13-20` | True for the auth-bound key, but the legacy non-auth seal is retained and `unlockLegacy` is callable; the OS gate is bypassable. |
| O-5 | "Malicious participant impact is DoS, not key theft." | `ROUTE_G_SECURITY.md:76`; `ROUTE_G_AUDIT.md:88` | Still wrong for the app-created vaults (legacy DKG, passphrase-only). The authenticated DKG mitigates it **if** used and **if** the roster is verified out of band. |
| O-6 | "no single phone can move the money" / "Any two can approve a payment" | `MainActivity.kt:210` | Still false: default `keepCosigner=true` keeps two shares on one phone; the second signer cannot see what it signs in the legacy path. |
| O-7 | "one share per participant" | `MainActivity.kt:2360-2361` | False for the default in-app create (two shares on one device; the third is discarded). |
| O-8 | "If the Keystore key is invalidated … the app reports …" | `ROUTE_F_SECURITY.md:56-58` | **Improved**: `load()` no longer decrypts; `KeystorePolicy` + UI surface the error. But `handleSealError` may fall back to the legacy seal, and the message then continues with a weaker mode. |
| O-9 | "Roles are application policy" | `Roles.kt:3-11, 38-41` | **Honest.** The disclaimer is correct; auditor is only a local no-signing path. |
| O-10 | "crash-safe nonce storage" | `nonces.rs`; docs | The app path still uses memory-only nonces; the new `request_guard` is a request/session guard, not a nonce store. The nonce store remains test-only. |
| O-11 | "The relay only handles ciphertext for round-2 packages" | `ROUTE_G_TEST_REPORT.md:33` | Imprecise: the relay handles public `p1`, commitments, shares, and now signed envelopes. |
| O-12 | "Participant impersonation prevented: NO — needs PKI" | `ROUTE_G_SECURITY.md:129` | The new identity/roster layer is a PKI-like primitive, but it is not wired into the app; the old statement remains true for the shipped flow. |

Two claims are **accurate** and should be kept: "the full spending key never exists" (for the
DKG path) and "testnet only" (`wallet_api.rs:55`).

---

## 6. Compatibility assessment (read-only, not built)

| Item | Status |
|---|---|
| `dkg_run` signature | unchanged (`distributed.rs:358`); app calls it |
| `dkg_run_authenticated` | new; requires identity + signed invite; no invite creator; not called by the app |
| `distributed_sign_peek/commit/reject` | new; not in the 20:19 bindings; reflection fails closed |
| `distributed_sign_start_pczt` | new; not called by the app |
| `distributed_sign_start`/`participate` | still present; `parse_req` now rejects no-PCZT requests; the app's real send uses `start` and the diagnostics uses `participate` → both broken |
| `Signer.sign_with_alpha_checked` | new; not in the 20:19 binding; app falls back to `signWithAlpha` |
| `inspect_pczt_for_signer` / `SignerTxView` | new; not in the 20:19 binding; the raw-address bug was fixed at 21:42 |
| `ed25519-dalek` | added to `Cargo.toml`; `Cargo.lock`/build not verified |
| Relay envelope fields | `relay.rs` now forwards `identity`/`sig`; `send_envelope` is used by the authenticated DKG; good |
| Relay duplicate slot | rejects a second live connection for the same participant; does not stop different-slot occupancy |
| Android manifest/build | biometric permission/dependency added; `src/test` added; no instrumentation |
| APK / `.so` | stale; must be rebuilt and the bindings regenerated before any device claim |

**Likely test regressions (not run):** `frost-core/tests/distributed.rs` uses the legacy
`distributed_sign_start`/`participate`; the new `parse_req` rejects its no-PCZT request, so the
test should fail. The Android unit tests are pure-policy tests and should pass after a build.

---

## 7. Missing negative tests

**Rust core (none of these exist):**

1. `dkg_run_authenticated` with a forged/expired/wrong-slot invite.
2. One identity in two roster slots; duplicate slot; duplicate `p1` for a slot; split roster.
3. Relay re-attributes `from`; envelope signature fails.
4. `p1`/`p2` from another ceremony; `p2` with the wrong ceremony id inside AEAD.
5. `distributed_sign_peek` with a request for another vault/roster/threshold/alpha/sighash/session.
6. `distributed_sign_commit` after a rejected/committed request; replay of the same request id
   and the same session id.
7. `distributed_sign_commit` with a `spkg` whose message differs from the approved sighash
   (the code checks; a test should pin it).
8. `distributed_sign_commit` with a package containing an extra/missing roster slot.
9. `inspect_pczt` on a real **padded** PCZT (dummy spends/outputs), internal-scope change,
   multiple outputs, a foreign output, a redacted memo, a transparent/Sapling bundle.
10. `RequestStore` restart/replay; `mark_committed` crash between session and request.
11. `identity` file replacement/inconsistency; fingerprint normalization.
12. `roster` local tamper (what does the signer accept?).

**Android (only pure-policy JVM tests exist):**

13. `SecurityBridge` fail-closed when the FFI is missing (unit, no device).
14. `inspect` with `orchardAddressHex` vs `unifiedAddress` (would have caught D-1).
15. `signProposal` **refuses** when inspection is unavailable (would have caught D-5).
16. `AuthSealer` invalidation/lockout/no-enrollment (instrumented).
17. `Store.unlockLegacy` is not reachable without the explicit recovery dialog.
18. Full wipe leaves no invoices/relay/rates.
19. Restore a funded vault with an older birthday.
20. A real end-to-end distributed send using `distributed_sign_start_pczt` + `peek` + `commit`
    (none exists).

---

## 8. What this review could not verify

- That the crate compiles (new modules, `ed25519-dalek`, `share.slot()`/`ak_bytes()`), that the
  bindings generate, or that the Android app builds.
- That `cargo test` passes; the legacy distributed test is expected to fail.
- On-device biometric behavior (device credential + `CryptoObject`, API 30–34; StrongBox).
- Whether a standard wallet PCZT (with padding/internal change) passes `inspect_pczt`
  (no test; D-8).
- Whether the relay's 100k-message/1 MiB caps and the client's unbounded `read_line` are
  exploitable in practice (no fuzz).
- The agents' further changes after 21:38.

---

## 9. Recommended order

1. **Wire the new flow or stop claiming it:**
   - use `dkg_run_authenticated` in the app (identity generation, invite creation/validation,
     roster/fingerprint screen);
   - use `distributed_sign_start_pczt` for the real send, `peek`/`commit`/`reject` on the signer;
   - regenerate the bindings and rebuild the `.so`/APK.
2. **Fix the address type** (`orchardAddressHex`) and make `signProposal`/`signDistributed`
   **refuse** when inspection is unavailable (no fail-open).
3. **Remove or hard-disable the legacy blind path** (`confirmLegacyBlind`,
   `distributed_sign_start`/`participate`), and make `parse_req` parse and verify a real PCZT
   (or delete it).
4. **Close the auth bypass:** delete the legacy sealed copy after a successful migration (keep
   recovery via backups), or require the legacy path to be explicitly re-authorized and
   re-sealed.
5. **Protect the new data at rest:** Keystore-wrap the identity seed; encrypt or delete stored
   PCZTs after commit/reject; set file permissions; add expiry/cleanup.
6. **Fix the reviewer for real PCZTs:** classify internal-scope change, ignore/flag padding
   actions, support multiple own spends (or document one-per-session), and add a real-PCZT test.
7. **Tests:** the list in §7, plus an end-to-end 3-device run with the new functions.
8. **Then** the remaining items: relay TLS/limits, `forgetAll`, atomic writes, share/account
   binding, `share_import` bounds, welcome copy/default cosigner, `FLAG_SECURE`, StrongBox.

---

## 10. Summary

> **Superseded by the Final delta (22:15) above.** The paragraphs below describe the 21:38
> state; the main flow is now wired in source (see the delta), though the artifact is stale and
> the remaining gaps are trust-on-first-use slot allocation, conditional OS enforcement,
> plaintext local secrets, unverified change/padding, and no executed tests.

The agents delivered a serious, mostly well-reasoned security core: a canonical intent derived
from the PCZT, a real review-first signer with one-shot request/session guards, an authenticated
DKG with signed invites/envelopes and duplicate detection, and an auth-bound Keystore key with a
proper failure policy. That is a large step beyond the previous snapshot.

But **none of it is end-to-end yet**: the app creates vaults with the legacy DKG, sends with the
legacy blind initiator, uses stale bindings, and fails open in
the local signing paths. The legacy blind path is still exposed and its "closed" comment is
false. The auth-bound key is undermined by the retained legacy seal. And the new core has no
Rust tests. Until those are fixed and verified on a rebuilt artifact, the honest description is:
**strong primitives, unverified integration, and two critical gaps (blind signing and
passphrase-only DKG) that remain reachable in the shipped flow.**
