# Frost Wallet — Transaction Review (final state)

**Snapshot:** 2026-12-19 **22:15** (+05). This replaces the 21:38 version. The review-first flow
is now wired in source: `dkgRunAuthenticatedBootstrap` for new vaults, `rosterAdopt` for legacy
vaults, `distributedSignStartPczt` for the initiator, and `distributedSignPeek/Commit/Reject` on
the signer. The hard gate is `inspectedProposalOrRefuse` (`MainActivity.kt:1654`).

**Artifact caveat:** the checked-in UniFFI bindings (20:19), `.so` (20:24) and APK (20:25)
predate the new Rust/Kotlin. No build was run. In the current APK the new FFI is **not present**;
`SecurityBridge` detects that and refuses (fail closed, clear message). "Wired" below means
**wired in source**, not "present in the built demo APK".

---

## 1. The flow as implemented

### 1.1 Proposal and hard review gate

`wallet_propose_pczt` builds the PCZT locally and returns `{pczt, sighash_hex, spends, fee_zat}`.

`inspectedProposalOrRefuse(prop)` (`MainActivity.kt:1654-1678`):

1. `SecurityBridge.inspect(prop.pczt, ak, vaultAddressForInspection)` (raw Orchard address
   preferred, `1040-1046`);
2. `ReviewPolicy.evaluate(...)` (refuses missing intent/ak, mainnet, blank recipient, zero
   amount, unknown outputs, intent mismatch; warns on high fee/long memo);
3. requires `view.sighashHex == prop.sighashHex`;
4. on any failure shows a refusal dialog and returns `null` — **there is no fallback**.

Both local signing (`signProposal`, `1700`) and distributed signing (`signDistributed`,
`3600`) call this gate before a share is used. This closes the previous fail-open.

### 1.2 Local signing

`signProposal` (`1692-1750`): device auth → `shareFor` → per-share `Signer.commit` →
`buildPackageWithIds` → `signWithAlpha` (or `signShareChecked` when the binding is present) →
per-share `verifyShare` → `aggregateWithIds` → `verifyFinal` → `applySpendSignature` →
`proveAndExtract` → broadcast confirmation.

### 1.3 Distributed initiator

`signDistributed` (`3589-3692`):

1. hard review gate;
2. `SigningPreconditions.initiator` (`SigningPreconditions.kt:17-62`) refuses when the bridge,
   PCZT, identity, roster or confirmed roster hash is missing, **or when `spends != 1`**;
3. `DeviceIdentity.ensure` + `store.shareFor(slot)` → `SecurityBridge.distributedSignStartPczt`
   (`3646`);
4. `applySpendSignature` → `proveAndExtract` → broadcast confirmation.

The core accepts several own spends with one shared alpha (`intent.rs:242-250`); the Android
initiator is **stricter** and refuses more than one spend (`SigningPreconditions.kt:35-40`).

### 1.4 Distributed signer

- `distributed_sign_peek` (`distributed.rs:1540`): loads identity + roster, binds the share to
  the slot, sweeps expired request payloads, waits for an encrypted `sreq`, verifies the
  envelope/roster/initiator, decrypts the payload, parses the `SignRequest`, re-inspects the
  PCZT, checks roster/vault/threshold/sighash/intent/alpha/session, then stores the request.
- `distributed_sign_commit` (`1672`): loads the stored record, checks the approved intent hash,
  re-inspects the stored PCZT, checks the package message **before** consuming nonces, checks
  the commitment slots against the roster, signs, burns the request/session (erasing the PCZT),
  then sends the share.
- `distributed_sign_reject` (`1839`): records the rejection (erasing the PCZT) and sends the
  reason to the initiator.
- Android review: `beginSignerPeek` (`3157`), `showSignerReview` (`3223`), approve
  (`3352`, single-use 5-minute `SigningApprovals`), reject (`3430`).

### 1.5 Request privacy

`SignRequest::encrypted_payload` (`distributed.rs:1322-1348`) puts the PCZT, intent hash,
sighash, alpha, vault key, roster digest and thresholds into one XChaCha20-Poly1305 ciphertext
under the room key, AAD `zkf-sreq-v1|sreq|<room>|<request_id>` (`1422-1477`). The relay sees only
the wrapper: `v`, `purpose`, `initiator`, `session_id`, `enc`, plus message size and timing.
`parse_encrypted` (`1353-1409`) refuses plaintext requests. Tests:
`tests/request_privacy.rs` (round-trip, tamper, request-id binding, room binding, truncation).

**Residual:** reject reasons (`sreject` JSON), message sizes/timing, participant slots and
session ids are still visible to the relay; a custom legacy peer can still send a clear request
(`parse_req` accepts a clear PCZT for compatibility, `584-623`), and that PCZT is inspected but
travels in clear.

### 1.6 Request store

- `mark_committed` / `mark_rejected` erase the stored PCZT and keep the request/session burn
  markers (`request_guard.rs:240-278`; tests `commit_removes_the_stored_pczt`,
  `reject_removes_the_pczt_but_keeps_the_request_id`).
- `sweep` removes PCZT payloads older than 24 h; burn markers stay
  (`request_guard.rs:285-315`; test `old_request_payload_expires_but_replay_stays_blocked`).
- `distributed_sign_peek` calls `sweep` before waiting (`distributed.rs:1555-1558`).
- **Residual:** the PCZT is plaintext in the request record until commit/reject/24 h; file
  permissions are not set explicitly; there is no transaction-height/expiry check (only the
  24 h storage TTL). `RequestRecord.created_at_unix` is used for the sweep, not for
  authorization.

### 1.7 Legacy path

`distributed_sign_participate` (`distributed.rs:767`) now inspects the PCZT and checks
message/alpha/slot and the package participants (`794-859`). It is **automated inspection, not
a user review**: there is no review screen on this path. The legacy initiator
`distributed_sign_start` still sends only `{message, alpha, initiator}` with **no PCZT**
(`661-671`), while the signer requires one, so the legacy pair is **incompatible**. The app keeps
it only behind diagnostics; the dialog still says "blind signer", which is stale (the core is
no longer blind, but the path is not an approval flow and does not work against the legacy
initiator).

---

## 2. Requirements and status

| # | Requirement | Source | In the built artifact | Executed |
|---|---|---|---|---|
| R-TR-1 | Review data parsed from the PCZT (outputs, change, fee) | yes (`intent.rs`, `inspect_pczt`) | **no** (bindings/.so stale) | no |
| R-TR-2 | Canonical intent object + hash | yes (`intent.rs:162-195`) | no | tests exist, not run |
| R-TR-3 | Approval bound to intent/sighash/PCZT | yes (`ApprovalState`, hard gate, commit re-check) | no | tests exist, not run |
| R-TR-4 | Remote signer reviews the same intent | yes (encrypted PCZT request + `peek`) | no | tests exist, not run |
| R-TR-5 | Package message checked before nonces | yes (`sign_with_alpha_checked`, `1492-1530`) | no | test exists, not run |
| R-TR-6 | Post-sign extraction re-checked against the intent | **no** (broadcast screen still uses UI values) | no | no |
| R-TR-7 | Reject + replay + erase/TTL | yes (`RequestStore`, `sweep`, `reject`) | no | tests exist, not run |
| R-TR-8 | Policy limits/allowlist | **no** | no | no |
| R-TR-9 | No unnecessary secrets to the signer | PCZT is sent (needed for inspection); relay gets ciphertext only | no | tests exist |
| R-TR-10 | Honest labels | mostly; legacy diagnostics text is stale | — | — |

---

## 3. Threat cases

| Case | Core | Android | Notes |
|---|---|---|---|
| Substituted recipient/amount | yes (intent from PCZT, mismatch refused) | yes (`ReviewPolicy` + gate) | change classification caveat below |
| Added/hidden output | yes (`unknown_outputs`, outputs listed) | yes | — |
| Change theft | partial: `is_change` only recognizes the caller's one external address; internal-scope change may be treated as a payment | review may refuse or show the amount wrong | **no real-PCZT change test** |
| Fee inflation | yes (fee = inputs − outputs) | warning > 0.01 ZEC | — |
| Foreign/dummy spend | yes (`ours`, `unknown`; shared-alpha rule) | yes | padding actions untested |
| Message swap after approval | yes (package message check before nonces) | yes | test exists, not run |
| Replay of an old request/session | yes (burn markers; 24 h payload TTL) | yes | no height expiry |
| Request in clear through the relay | no (encrypted) | n/a | reject reason/size/timing still visible |
| Malicious coordinator (holds a share) | signer sees the PCZT and can reject | yes | — |

---

## 4. Remaining defects / residuals

1. **Post-signing check is missing** — `showBroadcast` still shows `lastSendTo`/`lastSendAmount`;
   the extracted transaction is not decoded and compared to the intent.
2. **Change/padding classification** — `intent.rs:515` sets `is_change` only when the output
   equals the single external address passed by the caller. Internal-scope change or padding
   outputs can make `single_payment` fail or the amount wrong. No real-PCZT change test.
3. **Android one-spend limit** — `SigningPreconditions` refuses >1 spend; the core supports
   multiple same-alpha spends. Functional restriction, not a security hole.
4. **Request expiry** — only the 24 h storage TTL; no transaction height/expiry binding.
5. **PCZT at rest** — plaintext in the signer request record until commit/reject/24 h; the
   **initiator's** failed/timed-out request is not erased or swept (sweep runs only on the
   signer's `peek`), so it can remain indefinitely; file permissions not set explicitly.
6. **Legacy path** — automated inspection only, no user review, and the legacy initiator is
   incompatible (no PCZT). The diagnostics label is stale.
7. **Built artifact** — bindings/`.so`/APK are stale; the new flow is fail-closed but not
   demonstrable from the current APK until a rebuild.
8. **No policy limits** — no per-tx/daily cap, allowlist, or new-recipient interstitial.

---

## 5. Nonce safety

- A fresh `Signer` is created per request; `sign_with_alpha` consumes the nonce exactly once.
- The new commit verifies the package message **before** calling the checked sign
  (`distributed.rs:1492-1530`); a refusal does not consume the nonce
  (`signing_security.rs:19-53`).
- `RequestStore` burns the request/session before the share leaves; a retry cannot obtain a
  second share (`signing_security.rs:80-150`).
- A crash discards the nonce; the request guard survives, so the request cannot be replayed.
- Never add retry logic that re-signs a different package with the same nonce.

---

## 6. Status summary

| Item | Status |
|---|---|
| PCZT spend + output/intent parsing | implemented (`intent.rs`) |
| Canonical intent hash + session id | implemented; tests exist, not run |
| Hard review gate (local + distributed) | implemented (`inspectedProposalOrRefuse`) |
| Signer review/approve/reject | implemented (source-wired; artifact stale) |
| Encrypted signing request | implemented; privacy tests exist, not run |
| Request erase/TTL/sweep | implemented; tests exist, not run |
| Package message check before nonces | implemented; test exists, not run |
| Post-sign decoded re-check | **absent** |
| Change/padding classification for real PCZTs | **unverified** |
| Legacy path user review | **absent** (automated only; initiator incompatible) |
| Built APK with the new flow | **not built** |
