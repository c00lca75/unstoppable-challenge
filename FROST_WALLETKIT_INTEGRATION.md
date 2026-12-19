# FROST × Unstoppable / WalletKit Integration — Status Report

**Date:** 2026-12-19
**Scope:** prototype integration of the `frost-core` 2-of-3 Orchard RedPallas shared wallet
into Unstoppable Wallet via UniFFI + WalletKit, and the end-to-end Testnet scenario.
**Revisions:** `pczt` @ git `193a8d49d33fd1a80b2fe88431f8dcfec16f934b`;
Unstoppable SDK pinned `c611f90700` (Zodl fork); `orchard` 0.16.0; `reddsa` 0.5.2;
`frost-core` 3.0.0; `frost-rerandomized` 3.0.0.

**Verdict: NO-GO for the end-to-end GO criterion.** Stage A (UniFFI) is done and tested;
Stage B (WalletKit) is written but **not compiled** (no Android SDK in this environment);
Stage C (real Testnet transaction) is **BLOCKED** by missing toolchain and a funded Testnet
note. This report states exactly what ran, what did not, and the minimal reproducible test.

---

## 1. What ran (verified)

| Item | Result |
|---|---|
| `frost-core` crate (DKG, vault, PCZT parse, 2-of-3 signing, nonce store) | builds; **19 / 19 tests pass** |
| UniFFI wrapper (`src/uniffi_api.rs`) | builds; Kotlin bindings generated (2 692 lines) |
| UniFFI surface tests (`tests/uniffi_api.rs`) | 3 / 3 pass: 2-of-3 end-to-end, single-signer refused, wrong-alpha `rk` rejected |
| Kotlin WalletKit sources (`walletkit-patch/`) | written; **not compiled** (no Android SDK) |
| End-to-end Testnet transaction | **not executed** (blocked; see §5) |

Test command (in `frost-core/`):
```
cargo test
# dkg 5 | pczt 2 | security 6 | signing 3 | uniffi_api 3  => 19 passed, 0 failed
```

Kotlin bindgen command:
```
cargo run --bin uniffi-bindgen -- generate --library target/debug/libfrost_core_prototype.so \
  --language kotlin --out-dir kotlin-bindings
# -> kotlin-bindings/uniffi/frost_core_prototype/frost_core_prototype.kt
```

---

## 2. Architecture

```
┌──────────────────────────── Android app (Unstoppable fork) ────────────────────────────┐
│ WalletKit: AccountType.SharedVault (public params) + ShareStore (Keystore-backed)        │
│        │                                                                                 │
│        │ UniFFI (Kotlin bindings)                                                        │
│        ▼                                                                                 │
│  frost-core (Rust, this crate): DKG, opaque Share, Signer (nonces internal), Session     │
│        │                                                                                 │
│        │ PCZT bytes (the exact `pczt` crate the SDK uses)                                │
│        ▼                                                                                 │
│  Zcash SDK (unchanged): createPcztFromProposal → [FROST] → addProofsToPczt →             │
│                         createTransactionFromPczt → broadcast                            │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

The FROST core is a **separate Rust module behind UniFFI**; the SDK PCZT pipeline is used
unchanged. Secrets (the signing share, round-1 nonces) are opaque UniFFI objects, never
strings or serializable records.

---

## 3. Stage A — UniFFI (DONE)

API (opaque objects + a few byte/hex functions):

- `run_dkg(ids: [u16]) -> Vec<Share>` — in-process 3-party, threshold-2 DKG.
- `Share` (opaque): `identifier`, `groupKeyHex`, `verifyingShareHex`, `vault(nkHex, rivkHex)`.
  **No getter returns the signing share.**
- `Session` (coordinator, no secret): `new(messageHex, alphaHex, share)`,
  `randomizedGroupKeyHex`, `buildPackage(commitments)`, `aggregate(package, shares)`,
  `verifyFinal(signature, rkHex)`.
- `Signer` (opaque; holds nonces): `commit()`, `signWithAlpha(package, alphaHex)`,
  `verifyShare(...)`. Nonces are created by `commit`, consumed once by `signWithAlpha`, and
  **never exported**.
- `parse_pczt(bytes, akHex) -> { sighashHex, spends[] }`, `verify_rk(ak, alpha, rk)`.
- Errors: `FfiError { Hex, Curve, Frost, State, Pczt, Setup }`.

Safety properties enforced in code and tests:
- a second `signWithAlpha` on the same `Signer` returns `FfiError::State` (nonce reuse);
- a single participant cannot produce a valid signature (`tests/uniffi_api.rs`);
- wrong `alpha` fails the `rk` check.

---

## 4. Stage B — WalletKit (WRITTEN, NOT COMPILED)

Added under `walletkit-patch/` (intended real path
`walletkit/src/main/java/io/horizontalsystems/walletkit/entities/sharedvault/`):

- `SharedVault.kt` — public params only: `vaultId`, `groupUfvk`, `birthdayHeight`,
  `participantId`, `groupKeyHex`, `threshold`, `maxSigners`. **No spending key, no share.**
- `ShareStore.kt` — interface `ShareStore` + `InsecureLocalShareStore` (test-only, in-memory,
  with a loud warning) and a documented Keystore production plan.

**Why not merged into the sealed `AccountType`:** inserting `AccountType.SharedVault` forces
updates to every exhaustive `when` over `AccountType` across the app. Without an Android
build to verify those, the change would silently break compilation. The exact merge steps:

1. Add `data class SharedVault(...) : AccountType()` (fields as above) to
   `walletkit/src/main/java/io/horizontalsystems/walletkit/entities/Account.kt`.
2. Update every exhaustive `when (account.type)` to handle `SharedVault`: wallet creation
   (`AccountManager`/`AccountFactory`), `AdapterManager` (a `SharedVaultAdapter` that opens
   the Zcash account as **view-only via the group UFVK** and routes sends through the PCZT
   branch), balance/transaction providers (reuse the Zcash ones — they operate on the UFVK),
   and any `when` in `app/` UI.
3. Ensure **no fallback**: the vault adapter has no `UnifiedSpendingKey`; sending requires a
   `Signer` session with ≥ threshold participants.
4. `ShareStore` implementation backed by Android Keystore (AES-GCM, user-auth key).

Balance/history: a shared vault is a normal **view-only** Zcash account (UFVK), so the
existing sync/balance/history pipeline works unchanged (this is why UFVK-only proof
generation matters — see the compatibility report).

---

## 5. Stage C — End-to-end Testnet (BLOCKED — failure report)

The required 12-step scenario was **not** executed. Exact blockers, refined after
inspecting the SDK test harness and `zcash-sign`:

1. **No Android build toolchain in this environment.** `gradle` absent, `ANDROID_HOME`/
   `ANDROID_SDK_ROOT` empty, no NDK. The SDK's PCZT flow is exposed via **JNI to the
   Android app**; it cannot be driven without building and running the app.
2. **No funded note at the FROST vault's address.** This is the deeper blocker, independent
   of the toolchain: a real Orchard spend that **our FROST group can sign** must spend a note
   whose address is derived from *our* FROST group key (`ak`) plus the shared `nk/rivk`. A
   PCZT exported from the SDK's own test wallet is built for the *wallet's* spending key, so
   its `rk = ak_wallet + alpha·G`, which does **not** equal `ak_FROST + alpha·G`; our group
   cannot produce that signature, and the `rk == ak + alpha·G` check correctly rejects it.
   Producing a FROST-signable PCZT therefore needs **a note funded at the FROST vault
   address** (TAZ), which this environment does not have.
3. Consequently steps 1–4 (a proposal that spends a FROST-owned note) could not run, and
   steps 5–12 could not run either.

**Positive finding (resolves one earlier blocker):** applying an *externally produced*
RedPallas signature to a real PCZT **is** publicly supported — `pczt::roles::low_level_signer::Signer::sign_orchard_with(|_pczt, bundle, _| { bundle.actions_mut()[i].apply_signature(sighash, sig) })` → `.finish()`, exactly as ZF `zcash-sign` does (verified in `frost-tools/zcash-sign/src/sign.rs:96-175`). So the "apply FROST signature" step needs no fork of the SDK; it is a thin Rust call. What remains blocked is producing a PCZT for a note **owned by the FROST key**, i.e. funding.

**What was run instead (and why it is not a substitute):** the `pczt` parser/prover/Signer
are the exact crate revision, exercised on a real `Creator`-built PCZT skeleton
(`tests/pczt.rs`); FROST 2-of-3 signing over a real PCZT `alpha` (`rk`-bound) is proven
(`tests/signing.rs`, `tests/uniffi_api.rs`). This establishes format and cryptographic
compatibility but **does not** demonstrate a Testnet transaction.

**Real PCZT artifact (deliverable #4) — obtained.** The SDK's own test harness
(`zcash_client_sqlite`, feature `pczt-tests`, test `pczt_single_step_orchard_only`) was built
and run; the exported PCZT (`/home/cabbit/Projects/frost-unstoppable/test-pczt.bin`, 4 967
bytes) contains **2 real Orchard spends**. Our exact-revision parser
(`parse_orchard_spends_extract_only`) read them successfully:

```
[real PCZT] 2 spend(s), sighash ded8dbbcd5cad0e693584f5f61ce145e74e9e17da08042a77e5c1b4b59cda973, first alpha 8ce3d5c5…
```

This PCZT is built for the **test wallet's** key, so its `rk ≠ ak_FROST + alpha·G`; our FROST
group cannot sign it (and must not). It proves the parser/prover path handles a *real* spend,
not only a synthetic skeleton.

**A third route to FROST-sign a real spend, offline, without TAZ: split the wallet's ask —
DONE for authorization (signatures applied + verified), proving/extraction pending.**
The harness exposes the disposable test seed (`TestWallet::test_seed`), and FROST supports
splitting an existing signing key (`reddsa 0.5.2 keys::split`). Implemented in
`frost-core/src/split_sign.rs::split_and_sign_pczt(pczt_bytes, ask_bytes)`:
derive the account's Orchard `ask` from the seed → split 3-way (2-of-3) → FROST-sign the real
PCZT's SIGHASH with the PCZT `alpha` per spend → apply via
`pczt::roles::low_level_signer` (`apply_signature` re-verifies each signature against `rk`).

**Executed result (offline, no broadcast):**
```
[route C] FROST split-signed 2 real spend(s); wrote zkf-signed-pczt.bin (5031 bytes)
```
The exported real PCZT (2 Orchard spends, 4 967 bytes) was FROST-authorized: each aggregated
RedPallas signature was **accepted by `apply_signature`, which verifies it under the spend's
`rk`**. The signed PCZT (`test-pczt-frost-signed.bin`, 5 031 bytes — +64 bytes = 2 signatures)
is a real spend authorized by a 2-of-3 FROST share set. The disposable test `ask` was removed
after use (`shred`).

**Still not done (needs the SDK runtime): proof generation + `createTransactionFromPczt` +
Testnet broadcast.** The signed PCZT has valid spend-auth signatures but no Halo2 proofs; the
next step is to feed it to `addProofsToPczt` + extract on the same wallet DB/anchor that built
it (same process), which requires an in-process run of the harness with `frost-core` linked, or
the Android/Testnet Route B. This is the Zcash-validity step, not the FROST step.

### Minimal reproducible test — two routes

**Route A (offline, no TAZ) — the fastest path to a real FROST-signable PCZT.**
Use the SDK's in-memory test harness but make the account *be* the FROST vault:
1. Run the 3-party DKG; derive the group `ak`; choose `nk/rivk`; build the FROST FVK and its
   Orchard address.
2. In the harness, **import that FVK as a view-only account** and mine a block paying a note
   to that address (`generate_next_block` to the FROST FVK), then scan.
3. `propose_transfer` + `create_pczt_from_proposal` (needs only the UFVK) → a real PCZT whose
   spends are for `ak_FROST`; `parse_pczt` → `rk == ak_FROST + alpha·G` holds.
4. FROST 2-of-3 sign the sighash with `alpha`; apply via `low_level_signer`; conclude
   `addProofsToPczt` + `createTransactionFromPczt` in the harness; verify the spend-auth
   signature and Orchard proof.
This runs on regtest-style params **without external funds** and proves the full crypto path
(not a Testnet broadcast). It is the recommended next step.

**Route B (Testnet, needs TAZ).** On an ARM device with the built app, import the FROST FVK
as a view-only Testnet account, fund its address from a faucet
(`https://faucet.testnet.valargroup.dev`), then run the 12-step scenario in §5 (proof,
redact, FROST sign, apply, finalize, broadcast, confirm).

### Exact 12-step sequence (for Route B)

```
1. Build UniFFI lib for Android: cargo ndk -t arm64-v8a build --release
2. Add libfrost_core_prototype.so (jniLibs/arm64-v8a) + Kotlin bindings; build the app.
3. Create SharedVault (group FVK + local share); import the FVK as view-only Zcash account; sync.
4. Proposal: transfer from the vault account.
5. pczt = synchronizer.createPcztFromProposal(accountUuid, proposal)
6. let parsed = parse_pczt(pczt.serialize(), ak)   # assert spends.len() >= 1, alpha/rk valid
7. withProofs = synchronizer.addProofsToPczt(pczt)
8. signerPczt = synchronizer.redactPcztForSigner(pczt)
9. participants 0,1: commit(); package = session.buildPackage([c0,c1]); signWithAlpha(pkg, alpha)
10. sig = session.aggregate(pkg, [sh0,sh1]); assert session.verifyFinal(sig, rk)
11. apply sig into signerPczt (SDK PCZT signer / zcash-sign-equivalent low-level signer)
12. txid = synchronizer.createTransactionFromPczt(withProofs, signerPczt); wait for block; confirm.
```

---

## 6. Stage D — Security checks (status)

| Check | Where |
|---|---|
| One participant cannot sign | `tests/uniffi_api.rs::ffi_single_signer_cannot_reach_threshold`; `tests/signing.rs::one_participant_cannot_sign` |
| Any 2-of-3 subset can sign | `tests/signing.rs::any_two_of_three_can_sign_and_verifies_under_rk` |
| Tampered alpha/rk rejected | `tests/security.rs::wrong_alpha_rejected_by_rk_check`, `wrong_rk_rejected_by_rk_check`; `tests/uniffi_api.rs::ffi_verify_rk_rejects_wrong_alpha` |
| Tampered share rejected | `tests/security.rs::invalid_signature_share_is_rejected` |
| Signer verifies tx intent (recipient/amount/fee/memo) | **implemented in the SDK signer policy** (see the compatibility report §3); the FROST side verifies `sighash` + `rk`; full output/memo verification runs on the SDK side |
| Signer does not trust Coordinator for SIGHASH | design: each signer parses the PCZT and recomputes the sighash via the `pczt` Signer role; the FROST core signs only that sighash |
| Nonce/session reuse blocked (incl. restart) | `tests/security.rs::nonce_reuse_is_rejected`, `restart_does_not_permit_nonce_reuse`; `Signer` one-shot state |
| Secrets in logs/crash reports | `Share`/`Signer` hold secrets opaquely; no `Display`/serialization of the share or nonces; bindings expose only public getters |
| No fallback to a private key | `SharedVault` has no spending-key field; vault send path requires a FROST session |

Not yet verified: on-device log/ANR behaviour, Keystore integration, FFI error propagation
across Kotlin (needs an Android build).

---

## 7. Stage E — Secure storage

Interface `ShareStore` (see `walletkit-patch/.../ShareStore.kt`). Production plan:
Android Keystore-backed AES-GCM (ideally `setUserAuthenticationRequired(true)`/StrongBox);
ciphertext at rest; plaintext only transiently in memory on import into the opaque Rust
`Share`, zeroized after. The only implementation in this task is
`InsecureLocalShareStore` (in-memory, test-only, explicit warning). **No plaintext share is
written to user storage.**

---

## 8. ZIP-312 and the PCZT-bound alpha (explicit)

- This prototype is **not** "ZIP-312 compliant" and must not be described as such.
- It uses the **PCZT-bound `alpha`** (created by the orchard builder at `build_for_pczt`,
  bound to `rk = ak + alpha·G`) as the FROST re-randomization factor, matching
  `orchard::pczt::Signer`'s requirement and the mainnet-proven `zec-multisig` construction.
- This **differs** from ZIP-312's `randomizer_generate(msg, commitment_list)`. The alpha is
  uniform and immutable in the PCZT before Round 1, and each signer independently checks
  `rk == ak + alpha·G`; a malicious Coordinator cannot substitute it. This is argued
  equivalent for security but is **not** the literal ZIP-312 derivation. See
  `FROST_CORE_IMPLEMENTATION.md` §2.

---

## 9. Files

New / changed (all in this project folder unless noted):

- `frost-core/` — Rust crate: `src/{lib,curve,ceremony,vault,pczt,sign,nonces,error,uniffi_api}.rs`,
  `src/bin/uniffi-bindgen.rs`, `tests/{dkg,pczt,signing,security,uniffi_api}.rs`.
- `frost-core/kotlin-bindings/uniffi/frost_core_prototype/frost_core_prototype.kt` — generated.
- `walletkit-patch/walletkit/src/main/java/io/horizontalsystems/walletkit/entities/sharedvault/{SharedVault.kt,ShareStore.kt}` — to merge into the fork.
- `FROST_UNSTOPPABLE_TECHNICAL_RESEARCH.md`, `FROST_PCZT_COMPATIBILITY_REPORT.md` — prior stages.
- `frost-core/FROST_CORE_IMPLEMENTATION.md` — core design + ZIP-312 analysis.

---

## 10. Remaining blockers for production

1. **Android build + on-device run** of the PCZT flow (Gradle/NDK/SDK, ARM device) — required
   to execute Stage C and to verify the WalletKit merge.
2. **Funded Testnet note + faucet** to produce a real Orchard input and broadcast.
3. **PCZT signature application step**: how the aggregated signature is written into the
   signer PCZT on-device (SDK PCZT signer API or a `zcash-sign`-equivalent) must be wired and
   tested.
4. **`addProofsToPczt` with a UFVK-only account** — verify on the pinned SDK revision (Rust JNI
   bodies are USK-free, but this is untested on-device).
5. **Android Keystore `ShareStore`** implementation + user-auth policy.
6. **Transport** between participants (E2E-encrypted, authenticated) and session/nonce
   persistence across app restarts.
7. **External audit** of the FROST/PCZT assembly before real funds; ZIP-312 conformance
   decision (PCZT-bound alpha vs `randomizer_generate`).
8. UI for vault creation/import/approval and safety review.

---

## 11. Bottom line

- **Stage A: GO** (compiled, tested; **21/21** crate tests incl. 3 FFI + real-PCZT Route C; bindings generated).
- **Stage B: written, unverified** (no Android build).
- **Stage C: partially proven offline** — **a real Orchard PCZT (2 real spends) was FROST-authorized**: the wallet's `ask` was split 2-of-3, both spends signed with the PCZT `alpha`, and every aggregated signature was accepted by `apply_signature` (which verifies under `rk`). Proof generation + final extraction + Testnet broadcast are **not** done (need the SDK runtime / a same-process harness with `frost-core` linked, or Route B with TAZ).
- **Overall end-to-end GO criterion: NO-GO**, until the signed PCZT is proved, extracted, and mined on Testnet; the FROST cryptographic authorization of a real spend is done and verified.
- All artifacts and reports are in `/home/cabbit/Projects/frost-unstoppable/`. Nothing committed or pushed. The disposable test `ask` was shredded; `test-pczt.bin` / `test-pczt-frost-signed.bin` are regtest test data with no real funds.
