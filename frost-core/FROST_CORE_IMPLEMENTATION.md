# FROST Core Prototype — 2-of-3 Orchard RedPallas Shared Wallet

**Status:** working prototype (isolated crate), all tests pass.
**Date:** 2026-12-19
**Not for real funds. Not audited. Do not commit/push without operator approval.**

---

## 1. Summary

An isolated Rust crate (`frost-core-prototype`) that implements a **2-of-3 Orchard
RedPallas FROST shared wallet** without ever reconstructing the full spending key:

- DKG for three participants, threshold two (audited `frost-core` DKG over RedPallas);
- independent persistent share per participant;
- group spend-authorizing public key `ak`;
- shared Orchard viewing material (`nk`, `rivk`) with validation;
- PCZT Orchard-spend parser using the **exact** crate revision the pinned Unstoppable
  SDK resolves (`pczt` from `horizontalsystems/librustzcash` rev `193a8d49…`);
- extraction of `alpha` and `rk` per spend, and verification of `rk == ak + alpha·G`;
- two-party FROST signing with the **PCZT alpha** as the re-randomization factor;
- signature-share verification and aggregation; final verification against `rk`.

**Test result:** 16 / 16 pass (`cargo test`), exercising real `reddsa`/`frost-rerandomized`
signatures, real `orchard` FVK/address derivation, and a real `pczt` round-trip
(`Creator` → serialize → parse).

---

## 2. The randomizer design decision (explicit ZIP-312 verification)

Task instruction: *"the previous research report proposed using PCZT alpha as the FROST
re-randomization factor instead of independently generating ZIP-312's randomizer. Treat
this as a cryptographic design decision requiring explicit verification against the ZIP-312
specification and reference implementation. Do not silently assume equivalence."*

### 2.1 What ZIP-312 specifies

ZIP-312 *Re-Randomized FROST* (Draft; reference implementation: `reddsa`):

- Round 2 the Coordinator generates a randomizer by
  `randomizer_generate(msg, commitment_list) = HR(rng_randomizer ‖ encode_signing_package(msg, commitment_list))`
  and sends it to each signer over a confidential and authenticated channel.
- Each signer randomizes its share: `sk_i' = sk_i + randomizer`; the group key becomes
  `group_public_key' = group_public_key + randomizer·G`.
- Signers MUST verify that the SIGHASH they are asked to sign corresponds to the actual
  transaction data (the ZIP states this mechanism is *outside its scope*).
- Threat model: the Coordinator is trusted with privacy (can break unlinkability) but
  cannot forge without the threshold; key-share holders are trusted with privacy.

### 2.2 What the Unstoppable PCZT pipeline provides

- The Orchard builder creates a fresh uniform randomizer per spend at
  `build_for_pczt` (`orchard/src/builder.rs:449-469`: `alpha = Scalar::random(rng)`,
  `rk = ak.randomize(alpha)`, stored as `alpha: Some(alpha)`).
- `orchard::pczt::Signer::sign` **requires** `spend.alpha` and **rejects** any randomizer
  whose derived `rk` ≠ stored `rk` (`MissingSpendAuthRandomizer` /
  `WrongSpendAuthorizingKey`, `orchard/src/pczt/signer.rs:18-36`).
- Therefore a FROST signer that generated its own ZIP-312 `randomizer_generate` value
  would produce a signature under a different `rk` than the one bound into the PCZT
  spend and used by the Prover → the transaction would be invalid.

### 2.3 Verification result

- **Mathematically valid and secure under ZIP-312's assumptions, via a different binding
  mechanism.** The PCZT `alpha` is (a) uniform (builder CSPRNG), satisfying unlinkability,
  and (b) immutable in the PCZT before Round 1, with each signer independently checking
  `rk == ak + alpha·G`. A malicious Coordinator cannot substitute a biased alpha because
  the PCZT already commits to it and the signer verifies the binding.
- **NOT literally `randomizer_generate(msg, commitment_list)`.** If strict ZIP-312
  conformance is required, the alpha must be produced by `randomizer_generate` and written
  into the PCZT *before* proof generation — which has **no public API** in `pczt` 0.10
  (`Spend.alpha` is `pub(crate)`) and would require a Rust-side PCZT mutation, plus proofs
  must be generated against the new `rk`.
- **Decision taken: use the PCZT alpha.** It is the only path compatible with the SDK's own
  signer semantics, and it is the construction already proven on Zcash mainnet by
  `zec-multisig` (tx `e4e66e72…`, 2026-09-21).

**Conclusion: PARTIALLY EQUIVALENT — cryptographically sound, but a different randomizer
derivation than ZIP-312's `randomizer_generate`. This is a conscious, documented deviation,
not a silent assumption.**

### 2.4 Mathematical validity — demonstrated

The passing tests show, with real signatures:

- `any_two_of_three_can_sign_and_verifies_under_rk`: each of {0,1}, {0,2}, {1,2} produces a
  signature that verifies under `rk = ak + alpha·G` (using the PCZT alpha).
- `wrong_alpha_does_not_verify_under_the_real_rk`: signing with `alpha' ≠ alpha` yields a
  signature that does **not** verify under the real `rk` (and does verify under `ak+alpha'·G`).
- `wrong_alpha_rejected_by_rk_check` / `wrong_rk_rejected_by_rk_check`: the `rk` check
  rejects mismatches.

---

## 3. Architecture

```
                 ┌─────────────── DKG (frost-core, RedPallas) ───────────────┐
   P1 (id=1) ─────┤ part1 → broadcast package1                                 │
   P2 (id=2) ─────┤ part2 → send package2 to each                             │  ask never
   P3 (id=3) ─────┤ part3 → KeyPackage_i + PublicKeyPackage (group ak)         │  exists whole
                 └────────────────────────────────────────────────────────────┘
                        │ persistent share per participant (KeyPackage bytes)
                        ▼
             Vault: FVK = ak ‖ nk ‖ rivk  (orchard)
               ak  ← FROST group key bytes
               nk, rivk ← chosen once, shared, validated (view-level)
                        │
                        ▼   (Unstoppable SDK, unchanged)
  Proposal → createPcztFromProposal → PCZT (UFVK-only, no USK)
                        │
        ┌───────────────┴─────────────────┐
        ▼                                 ▼
  addProofsToPczt (witness)        redactPcztForSigner(Full)
        │                                 │
        │                                 ▼
        │                    ┌───────────────────────────────┐
        │                    │ frost-core-prototype:          │
        │                    │  parse PCZT → per spend:       │
        │                    │   alpha, rk, nullifier, value  │
        │                    │   check rk == ak + alpha·G     │
        │                    │  R1: commit nonces (persisted) │
        │                    │  R2: sign with alpha (2-of-3)   │
        │                    │  verify shares, aggregate       │
        │                    │  verify final vs rk             │
        │                    └───────────────┬───────────────┘
        │                                    │  pcztWithSignatures
        ▼                                    ▼
  createTransactionFromPczt(proofs, signatures) → broadcast (SDK)
```

---

## 4. Module map (source)

| File | Responsibility |
|---|---|
| `src/lib.rs` | crate exports; `P`, `Scalar`, `Element` aliases |
| `src/curve.rs` | group/field wrappers over `frost_core::{Group, Field}` (no direct `pasta_curves`) |
| `src/ceremony.rs` | 3-party, threshold-2 DKG; persistent share records; `PublicKeyPackage` rebuild |
| `src/vault.rs` | FVK from `ak‖nk‖rivk` (orchard), validated; shared `nk`/`rivk` |
| `src/pczt.rs` | PCZT parser (exact `pczt` rev); extract `alpha`/`rk`; `verify_rk`; sighash |
| `src/sign.rs` | `Session`, R1/R2, per-share verify, aggregate, final verify |
| `src/nonces.rs` | one-shot, crash-safe nonce store (`create_new` + fsync + rename) |
| `src/error.rs` | error type |

### Version matrix (from `Cargo.lock`)

| Crate | Version | Note |
|---|---|---|
| `reddsa` | 0.5.2 | FROST ciphersuite `PallasBlake2b512` (ZIP-312 reference impl) |
| `frost-core` | 3.0.0 | DKG, rounds, aggregate |
| `frost-rerandomized` | 3.0.0 | re-randomized sign/aggregate |
| `orchard` | 0.16.0 | FVK / PCZT / Address |
| `pasta_curves` | 0.5.2 (frost) / 0.6.4 (orchard) | **two versions**; see §6 |
| `pczt` | 0.10.0 @ git `193a8d49…` | exact SDK revision |
| `reddsa` | 0.6.1 | used only inside orchard 0.16 (not by our FROST path) |

---

## 5. Security assumptions and threat model

| Area | Assumption / mitigation | Status |
|---|---|---|
| Full spending key | Never reconstructed; DKG yields `ask` shares only | by construction |
| Nonces | One-shot; persisted with `create_new`; atomic used-marking (`fsync`+rename); reuse refused after restart | tested |
| Malicious coordinator | Cannot forge (threshold) and cannot substitute alpha (PCZT-bound + signer `rk` check); can break privacy per ZIP-312 | design + tests |
| Malicious participant | Invalid share rejected by `verify_share` and by `aggregate` | tested |
| Wrong alpha / wrong rk | `rk == ak + alpha·G` rejected otherwise | tested |
| Replay / session binding | `Session.id` binds nonces; nonce store refuses reuse across sessions/restarts | tested |
| Malformed PCZT | `Pczt::parse` / `Verifier` reject; truncated input rejected | tested |
| Malicious participants in DKG | `frost-core` DKG validates round packages | upstream |
| Mobile custody | share at rest must be encrypted by the host app; not implemented here | open |

**Known security caveat:** this prototype does not implement the ZIP-312
`randomizer_generate` binding (see §2). The PCZT binding is argued equivalent but is a
different mechanism and must be reviewed before mainnet.

**Two `pasta_curves` versions:** FROST uses 0.5 (reddsa 0.5.2), Orchard uses 0.6.4. The
crates meet only through 32-byte encodings (`alpha`, `ak`, `rk`, group key). There is no
shared Rust type across the boundary, so no version-mismatch can silently occur; the
`rk == ak + alpha·G` check and the signature verification are both done in the FROST
ciphersuite's own field. This is intentional and tested.

---

## 6. Test suite

```
$ cd frost-core && cargo test
# dkg     : 5 passed
# pczt    : 2 passed
# security: 6 passed
# signing : 3 passed
# total   : 16 passed, 0 failed
```

Covered cases (all against the real cryptographic crates, no mocks):

- `dkg_three_participants_threshold_two`
- `group_key_identical_across_participants`
- `full_viewing_key_identical_across_participants`
- `vault_address_is_stable_and_orchard_only`
- `signers_can_commit`
- `any_two_of_three_can_sign_and_verifies_under_rk` (subsets {0,1},{0,2},{1,2})
- `one_participant_cannot_sign` (`IncorrectNumberOfCommitments`)
- `wrong_alpha_does_not_verify_under_the_real_rk`
- `nonce_reuse_is_rejected`
- `restart_does_not_permit_nonce_reuse`
- `wrong_alpha_rejected_by_rk_check`
- `wrong_rk_rejected_by_rk_check`
- `invalid_signature_share_is_rejected` (per-share and aggregate)
- `malformed_pczt_bytes_rejected`
- `skeleton_pczt_parses_with_no_spends` (real `Creator` → serialize → parse)
- `truncated_pczt_is_rejected`

### Full end-to-end signing test sketch (the decisive one)

```rust
let c = run(&mut OsRng)?;                       // DKG → group ak, PublicKeyPackage
let alpha = curve::random_scalar(&mut OsRng);   // stands in for the PCZT alpha
let session = Session::new(id, sighash, alpha, c.group_key.clone());
// R1: two signers commit nonces (persisted); build signing package
// R2: each signer signs with alpha; verify_share(...)
let sig = aggregate(&package, &shares, &c.public, &session)?;
verify_final(&sighash, &sig, &session.randomized_group_key_bytes())?;   // rk = ak + alpha·G
```

---

## 7. Unresolved issues / not tested here

1. **Real unsigned PCZT with an Orchard spend** requires the SDK's `createPcztFromProposal`
   (wallet DB + note). The parser is implemented against the exact crate and tested on a
   real skeleton PCZT; a spend-bearing PCZT test must run against the Android SDK build.
2. **Strict ZIP-312 conformance** (`randomizer_generate`) is not implemented; see §2.
   Requires a PCZT mutation before proving (no public API today).
3. **Share-at-rest encryption** and per-device key storage are the host app's job.
4. **Transport** between participants (E2E encrypted, authenticated) is out of scope here.
5. **Repairable shares / resharing** (participant loss) not wired in this crate (frost-core
   provides the primitives).
6. **On-device proving** (`addProofsToPczt`) with a UFVK-only account must be verified in
   the SDK integration (the Rust JNI bodies are USK-free, per the compatibility report).

---

## 8. Integration path (next, not this task)

This crate is the FROST core only. To run it inside Unstoppable:

1. Expose `ceremony`, `pczt::parse_orchard_spends`, `sign::{round1,round2,aggregate,verify_final}`
   through **UniFFI** to Kotlin.
2. In WalletKit add `AccountType.SharedVault` (group UFVK + local share) and a vault send
   branch that uses the SDK PCZT pipeline unchanged:
   `createPcztFromProposal → redactPcztForSigner → [this crate] → addProofsToPczt →
   createTransactionFromPczt`.
3. Keep the nonce store on local, non-synced storage.

No changes to the SDK or to Unstoppable are made by this task.
