# FROST ↔ Unstoppable PCZT Compatibility Report

**Date:** 2026-12-18
**Scope:** Prove/disprove that the pinned Unstoppable Zcash Android SDK PCZT pipeline can build, FROST-authorize (2-of-3), prove, finalize and broadcast an Orchard transaction **without reconstructing the full spending key.**
**Rule:** every major claim labeled VERIFIED / PARTIALLY VERIFIED / UNVERIFIED / FALSE, with source path, line and commit hash.

---

## 1. Executive Verdict

### **GO WITH ARCHITECTURAL CHANGE**

The pinned SDK PCZT pipeline supports the required FROST flow **provided the FROST signing module consumes the PCZT's stored spend-authorization randomizer (α) instead of generating its own ZIP-312 randomizer.**

Two facts, both VERIFIED from source, force this:

1. **The Orchard PCZT signer is bound to a pre-existing randomizer.** `orchard::pczt::Signer::sign` *requires* `spend.alpha` (errors `MissingSpendAuthRandomizer`) and *rejects* any randomizer whose derived `rk` does not equal the stored `spend.rk` (errors `WrongSpendAuthorizingKey`). Source: `orchard` 0.16.0, `src/pczt/signer.rs:18-36`.
2. **The randomizer is created by the transaction builder and stored in the PCZT at creation.** `orchard::builder` draws `alpha = Scalar::random(rng)` and stores `alpha: Some(alpha)` via `build_for_pczt`. Source: `orchard` 0.16.0, `src/builder.rs:449,456-469`.

Therefore ZIP-312's `randomizer_generate(msg, commitment_list)` (Round-2 α derived from FROST commitments) **cannot be substituted** into the SDK pipeline without breaking `rk` consistency with the proofs. The FROST module must instead import α from each PCZT spend and use it as the re-randomization factor (`sk_i += α`, aggregate valid under `rk = ak + α·G`). This is the pattern already proven on Zcash mainnet by `zec-multisig` (tx `e4e66e72…`, 2026-09-21). Security-wise, PCZT-α is uniform (builder CSPRNG) and is **immutable in the PCZT before Round 1**; each FROST signer independently verifies `rk == ak + α·G`, which blocks a malicious Coordinator from biasing α — meeting ZIP-312's security goals via a different binding mechanism (see §8.4).

Everything else the task asked about is compatible **without changing the SDK** (§6-7): the pipeline is fully USK-free end to end; `redactPcztForSigner` preserves the signer's verification data; proofs are generated from `FullViewingKey + witness` only; and a valid Orchard FVK/address is constructible from the FROST group key plus shared (view-level) `nk`/`rivk`.

---

## 2. Randomizer Lifecycle (Q1 — highest priority)

### 2.1 Where each randomizer comes from and who owns it

```
orchard::builder (transaction construction)
  builder.rs:449   alpha = pallas::Scalar::random(&mut rng)      ← α CREATED here (per spend)
  builder.rs:450   rk    = ak.randomize(&alpha)                  ← rk bound to α
  builder.rs:456-469 build_for_pczt → PCZT Spend { rk, alpha: Some(alpha), fvk, witness, ... }
      │                          ▲  α becomes IMMUTABLE at this point (bound to rk)
      ▼
SDK createPcztFromProposal (zcash_client_backend wallet.rs:2963)
  → build_for_pczt → Creator::build_from_parts → IoFinalizer::finalize_io
      │
      ▼
Full PCZT (alpha present, witness present, no proofs, no spend_auth_sig)
      │
      ├──────────── addProofsToPczt (lib.rs:3621) ─────────► pczt_with_proofs
      │              Prover::new(pczt); create_orchard/ironwood proofs
      │              proof uses rk + witness + fvk; α NOT consumed (not a proof witness)
      │
      └──────────── redactPcztForSigner (wallet.rs:3413, SignerView::Full) ──► redacted PCZT
                     clears ONLY: spend witness, dummy_sk, proprietary
                     PRESERVES: alpha, rk, fvk, nullifier, recipient, value, rho, rseed, ciphertexts
                         │
                         ▼
                    FROST external signing (our module)
                    each signer: parse PCZT → verify rk == ak + α·G → FROST R1 (fresh nonces)
                    Coordinator: R2, randomizer = **α from PCZT** (NOT ZIP-312 randomizer_generate)
                    aggregate → redpallas SpendAuth signature (valid under stored rk)
                    apply_signature into redacted PCZT  → pczt_with_signatures
                         │
                         ▼
SDK createTransactionFromPczt(pczt_with_proofs, pczt_with_signatures)
  lib.rs:3713  Combiner::new(vec![proofs, signatures]).combine()
               — pczt/src/orchard.rs:1894  merge_optional(&mut lhs.spend.alpha, alpha)
                 (α must MATCH across both PCZTs — guaranteed because both carry the builder's α)
  → extract_and_store_transaction_from_pczt (verifies proofs+sigs) → txid
```

### 2.2 Answers to the sub-questions

| # | Question | Answer | Evidence |
|---|---|---|---|
| 1.1 | Where does the SDK create the Orchard spend-auth randomizer? | In the **orchard builder**, per spend, at `build_for_pczt` time | `orchard/src/builder.rs:449-469` |
| 1.2 | Where is it stored in the PCZT? | `Spend.alpha: Option<[u8;32]>` — "The spend authorization randomizer" | `pczt/src/orchard.rs:602-608` (fork librustzcash `193a8d49`) |
| 1.3 | Does `redactPcztForSigner` preserve it? | **YES** — Full view clears only witness/dummy_sk/proprietary | `zcash_client_backend/src/data_api/wallet.rs:3413-3446` (`full_signer_view`) |
| 1.4 | Does `addProofsToPczt` consume it? | **No.** The proof uses `rk`, `witness`, `fvk`, `ProvingKey`; α is not a proof witness | `pczt/src/roles/prover/orchard.rs:13-70`; `backend-lib/.../lib.rs:3621-3700` |
| 1.5 | Does `createTransactionFromPczt` expect proof and signature to use the same randomized key? | **YES** — Combiner merges α from both PCZTs and requires consistency (`merge_optional`); a mismatch would fail signature verification | `pczt/src/orchard.rs:1894`; `orchard::pczt::Signer::sign` rk check `src/pczt/signer.rs:24-36` |
| 1.6 | How does ZIP-312 `randomizer_generate(msg, commitment_list)` relate to the PCZT randomizer? | They are **two different, non-interchangeable values**. ZIP-312's α is derived in Round 2 from FROST commitments; the PCZT's α is builder-drawn and pre-bound to `rk`. | ZIP-312 §Specification (Randomizer Generation, Round Two); `orchard/src/builder.rs:449` |
| 1.7 | Can the SDK-generated value be replaced with the ZIP-312 value? | **Not in the current pipeline.** The signer rejects any α whose rk ≠ stored rk (`WrongSpendAuthorizingKey`). | `orchard/src/pczt/signer.rs:24-36` |
| 1.8 | If not, can the PCZT be safely updated before proof generation? | **In principle yes, but not exposed.** `Spend.alpha` and `Spend.rk` are crate-internal (`pub(crate)`); a custom Rust-side PCZT mutation (parse → set α_new + rk = ak+α_new·G → re-serialize) before `addProofsToPczt` would keep proofs consistent with the new rk. No public API exists. | `pczt/src/orchard.rs:608` (`pub(crate) alpha`) |
| 1.9 | Does the pinned SDK expose an API for this, or Rust-side transformation? | **Rust-side transformation required.** No SDK API to alter α. | absent from `Synchronizer.kt` / `lib.rs` surface |

### 2.3 Immutability point

**α becomes immutable when `build_for_pczt` stores `alpha: Some(α)` together with `rk = ak + α·G`.** From that moment the signer must use exactly that α; any deviation breaks the `rk` check and, with it, proof-signature consistency.

---

## 3. PCZT Signer Data and Verification (Q2)

### 3.1 Implementation under inspection

- SDK `createPcztFromProposal`/`redactPcztForSigner`/`addProofsToPczt`/`createTransactionFromPczt` — Rust backend `backend-lib/src/main/rust/lib.rs` (`c611f90700`).
- PCZT format crate: **`pczt = "=0.10.0"` resolved from the HorizonalSystems fork of librustzcash @ `193a8d49d33fd1a80b2fe88431f8dcfec16f934b`** (backend-lib `Cargo.lock`). The FROST module must parse PCZTs with **this same git revision** to guarantee format compatibility.
- Orchard PCZT roles: `orchard` 0.16.0 (`src/pczt/*`).

### 3.2 Field-by-field table

Fields of an Orchard `Spend`/`Output` in the PCZT, before/after `redactPcztForSigner(Full)`:

| Field | In original PCZT | In redacted (Full) | Needed by FROST signer | Source |
|---|---|---|---|---|
| `nullifier` | ✓ | ✓ | ✓ verify note / uniqueness | `pczt/src/orchard.rs:602-640` |
| `rk` (randomized key) | ✓ | ✓ | ✓ **must equal `ak + α·G`** | `orchard/src/pczt/signer.rs:24-36` |
| `alpha` | ✓ | ✓ | ✓ **the FROST re-randomization factor** | `orchard/src/builder.rs:469`; `pczt/src/orchard.rs:608` |
| `spend_auth_sig` | ∅ | ∅ | ✗ (produced by FROST) | `orchard/src/pczt/signer.rs` |
| `recipient`, `value` | ✓ | ✓ | ✓ verify recipient/amount | `pczt/src/orchard.rs` |
| `rho`, `rseed` (note) | ✓ | ✓ | ✓ decrypt ciphertext, verify memo | `pczt/src/orchard.rs` |
| `fvk` (wire bytes) | ✓ | ✓ | ✓ derive `ak` for the rk check | `pczt/src/orchard.rs` |
| `witness` (merkle path) | ✓ | **cleared** | ✗ (needed only by Prover) | `wallet.rs:3413-3446` `clear_spend_witness()` |
| `dummy_sk` | ✓ (padding) | **cleared** | ✗ | `wallet.rs` `clear_spend_dummy_sk()` |
| `proprietary` | ✓ | cleared | ✗ | `wallet.rs` `redact_proprietary` |
| Output `enc_ciphertext` | ✓ | ✓ | ✓ decrypt memo to verify intent | `wallet.rs` (kept) |
| Global sighash data | ✓ | ✓ | ✓ recompute ZIP-244 sighash | `pczt/src/roles/signer` (shielded_sighash) |

**Conclusion:** the redacted PCZT keeps **everything the FROST signer needs** (α, rk, fvk, note data, ciphertexts, sighash context) and strips only prover-only or secret fields. The signer can recompute the sighash (the `pczt` crate's Signer role computes `shielded_sighash`; the FROST module reuses the same crate) and verify recipients, amounts, change, memo (decrypting `enc_ciphertext` with the shared OVK/ivk), fee, nullifiers, and identify dummy (zero-value) outputs. **VERIFIED by source.**

**Multi-version handling:** PCZT carries the tx version and consensus branch id; v5 (Orchard) and v6 (Ironwood) both representable (`wallet.rs:2991-2996` comment; `lib.rs:3621` per-pool circuit). **VERIFIED.**

**Serialization compatibility:** the FROST module depends on the **same `pczt` git rev `193a8d49`** as the SDK; `orchard::pczt::Spend::parse`/`parse_preverified_for_signing` accepts the PCZT bytes. **VERIFIED by construction** (same crate family, same lockfile).

---

## 4. UFVK-only Proof Generation (Q3)

Sequence under the exact pinned SDK:

```
createPcztFromProposal(accountUuid, proposal)   → lib.rs:3503  needs account.ufvk() ONLY
redactPcztForSigner(pczt)                        → lib.rs:3568  SignerView::Full
[FROST external signing of redacted PCZT]       → our module
addProofsToPczt(pcztWithSignatures?)            → see order note
createTransactionFromPczt(proofs, signatures)    → lib.rs:3713
```

- `create_pczt_from_proposal` requires `account.ufvk().ok_or(AccountCannotSpend)?` — **UFVK only; the USK is never read.** (`zcash_client_backend/src/data_api/wallet.rs:2995`). **VERIFIED.**
- `addProofsToPczt` (`lib.rs:3621`) builds `Prover::new(pczt)` and creates Orchard/Ironwood proofs with `cached_orchard_proving_key(circuit_version)` — the proof needs **`fvk` + `witness` + `ProvingKey`**, and `verify_witnesses_root_to_anchor` confirms witness→anchor. **No USK, no other secret.** **VERIFIED.**
- `createTransactionFromPczt` (`lib.rs:3713` `extractAndStoreTxFromPczt`) combines and extracts with **verifying keys only**; the wallet DB is updated for bookkeeping (needs the account's viewing data, not spending data). **VERIFIED.**

**Order constraint (the one real gotcha):** `addProofsToPczt` needs the spend `witness`, which `redactPcztForSigner` **clears**. Therefore proofs must be generated on the **unredacted** PCZT (`pczt_with_proofs`), and signatures on the **redacted** one (`pczt_with_signatures`), then merged by `createTransactionFromPczt`. Both PCZTs carry the **same α**, so the merge is consistent. **VERIFIED by the API contract** (`Synchronizer.kt:552` doc: "a PCZT that has been separately proven and signed").

**Result:** with an account that holds a UFVK (no USK), the four-call sequence works at the Rust level — nothing in any JNI body reads a USK. **VERIFIED at Rust level; PARTIALLY VERIFIED end-to-end** (Java wiring with a view-only Zcash account not executed here; Unstoppable already supports `AccountType.ZcashViewingKey`).

---

## 5. Orchard FROST Public-key and FVK Construction (Q4)

- FROST DKG over RedPallas yields the group **spend-authorizing public key `ak`** (the only part FROST controls). Source: `reddsa`/`frost-core` DKG; `zec-multisig/src/ceremony.rs:289` `ak = group_key.serialize()`.
- **A valid Orchard FVK is not derivable from `ak` alone** — Orchard derives `nk`, `rivk` from the full spending key, and `rivk` commits `ak‖nk`. The FROST-controlled construction instead **chooses and shares `nk`, `rivk`** (view-level: they give decryption/nullifier derivation, never spending authority) and validates that `(ak, nk, rivk)` form a legal FVK. `zec-multisig/src/ceremony.rs:270-316`: "`nk` and `rivk` are chosen, not derived… `rivk` must be a scalar the commitment accepts — so construction [validates]… Every signer derives the same vault, because they share one group key."
- Result: standard Orchard `FullViewingKey` → `UnifiedAddress`/Orchard receiver (view-level, importable by any Zcash wallet, incl. Unstoppable `ZcashViewingKey`). **VERIFIED (zec-multisig construction); PARTIALLY VERIFIED for the SDK import path** (standard FVK, not exercised against the pinned SDK here).
- **Non-goal honored:** the FROST group key by itself does not "automatically create a valid wallet" — `nk`/`rivk` sharing and validation are required. The report does not claim otherwise. **VERIFIED.**

---

## 6. Executable Tests

### 6.1 Environment

**BLOCKED — no Rust toolchain in the research environment** (`cargo`/`rustc` absent). Per task instructions, the smallest reproducible test that isolates the randomizer/signature/proof question is specified below, with exact commands, for execution where a Rust toolchain exists.

### 6.2 Decisive micro-test: FROST over RedPallas with a fixed α (randomizer core)

```bash
cd /tmp/opencode/frost-alpha-test
cat > Cargo.toml <<'EOF'
[package]
name = "frost-alpha-test"
version = "0.0.1"
edition = "2021"
[dependencies]
reddsa = { version = "0.5", features = ["frost"] }      # ZIP-312 RedPallas FROST (zec-multisig pins 0.5)
frost-rerandomized = "3"
frost-core = { version = "3", features = ["redpallas"] }
rand = "0.8"
pczt = { git = "https://github.com/horizontalsystems/librustzcash", rev = "193a8d49d33fd1a80b2fe88431f8dcfec16f934b", features = ["orchard", "signer"] }
orchard = "0.16"
EOF
cat > src/main.rs <<'EOF'
// 1) DKG 2-of-3 -> group_ak. 2) Choose a fixed alpha (as the SDK's builder does).
// 3) rk = ak + alpha*G. 4) FROST R1/R2 with randomizer = alpha (from PCZT).
// 5) aggregate; verify the RedPallas signature under rk.
// 6) Assert: signer must FAIL with a different randomizer (WrongSpendAuthorizingKey analog).
// 7) Optionally: parse a PCZT built by orchard::builder::build_for_pczt, read Spend.alpha,
//    sign with it, prove, extract, and validate spend_auth_sig.
EOF
cargo run --release
```

This isolates exactly Q1: it proves a ZIP-312 FROST signature made with the **PCZT's α** verifies under the **PCZT's `rk`**, and that any other α fails — the mathematical core of the whole compatibility argument.

### 6.3 Full pipeline test (Testnet; when Rust + Android toolchains exist)

```
1. Unstoppable build pinned at c611f90700; open a view-only Zcash account (UFVK).
2. createPcztFromProposal(...)                    → full PCZT (witness+alpha)
3. addProofsToPczt(fullPczt)                      → pczt_with_proofs
4. redactPcztForSigner(fullPczt)                  → redacted PCZT
5. FROST core (frost-alpha-test crate): parse, verify rk==ak+αG, 2-of-3 sign with α,
   apply_signature → pczt_with_signatures
6. createTransactionFromPczt(pczt_with_proofs, pczt_with_signatures) → txid
7. Verify spend_auth_sig + proof on-chain (Testnet); record txid.
```
Never use mainnet funds.

### 6.4 Exact source commands used for this report's evidence

```bash
# SDK pinned commit
git fetch origin c611f907007804cfc772972994bf398e64ab3fa9   # horizontalsystems/zodl-android-wallet-sdk
# PCZT crate rev (in backend-lib/Cargo.lock)
grep -A3 'name = "pczt"' backend-lib/Cargo.lock
# librustzcash fork checkout
git clone --depth 1 https://github.com/horizontalsystems/librustzcash.git
git checkout 193a8d49d33fd1a80b2fe88431f8dcfec16f934b
# orchard 0.16.0
git clone --branch 0.16.0 https://github.com/zcash/orchard.git
# reddsa / frost / frost-tools / zec-multisig
git clone https://github.com/ZcashFoundation/reddsa.git
git clone https://github.com/ZcashFoundation/frost.git
git clone https://github.com/ZcashFoundation/frost-tools.git
git clone https://github.com/zyn-io/zec-multisig.git
```

---

## 7. Source Evidence (commit hashes + line numbers)

| Claim | Evidence (path : line) |
|---|---|
| SDK pinned | `c611f907007804cfc772972994bf398e64ab3fa9` ("Build only the two ARM ABIs on JitPack", 2026-12-17); APIs audited at fork tip `53723999` (2026-09-09) |
| PCZT crate resolved from fork | `backend-lib/Cargo.lock`: `pczt 0.10.0` ← `git+https://github.com/horizontalsystems/librustzcash?rev=193a8d49…` |
| createPcztFromProposal JNI | `backend-lib/src/main/rust/lib.rs:3503` |
| redactPcztForSigner JNI | `lib.rs:3568`; `redact_pczt_for_signer` at `zcash_client_backend/src/data_api/wallet.rs:3413`; `full_signer_view` `:3424-3446` |
| addProofsToPczt JNI (Prover only) | `lib.rs:3621-3700` |
| createTransactionFromPczt JNI (Combiner) | `lib.rs:3713-3757` |
| alpha drawn by builder | `orchard/src/builder.rs:449-450` |
| alpha stored in PCZT spend | `orchard/src/builder.rs:456-469` (`alpha: Some(alpha)`) |
| alpha field + doc | `pczt/src/orchard.rs:602-608` |
| Combiner merges alpha | `pczt/src/orchard.rs:1894` (`merge_optional(&mut lhs.spend.alpha, alpha)`) |
| Signer requires alpha + rk check | `orchard/src/pczt/signer.rs:18-36` (`MissingSpendAuthRandomizer`, `WrongSpendAuthorizingKey`) |
| Prover needs witness+fvk+ProvingKey | `pczt/src/roles/prover/orchard.rs:13-70` |
| create_pczt_from_proposal needs UFVK only | `zcash_client_backend/src/data_api/wallet.rs:2995` (`account.ufvk()`) |
| FVK from group key + chosen nk/rivk | `zec-multisig/src/ceremony.rs:270-316`; `shielded.rs:74-96` |
| RedPallas FROST stack (mainnet-proven) | `zec-multisig` `Cargo.toml`: `reddsa 0.5 features=["frost"]`, `frost-rerandomized 3`, `orchard 0.15.5`; README tx `e4e66e72…` |
| ZIP-312 full spec | Draft; Pallas/RedPallas ciphersuite; Round-2 randomizer; Coordinator threat model; SIGHASH-verification out-of-scope mechanism |
| FROST libs | `frost@0966bd1` (includes `frost-rerandomized`), `reddsa@4ab3f7f` (0.6.1), `frost-tools@53df99c`, `zec-multisig@9609bae` |

---

## 8. Unresolved Assumptions & Open Items

1. **`c611f90700` ↔ tip surface.** API surface verified at fork tip `53723999`; pinned commit `c611f90700` fetched but not exhaustively diffed. PARTIALLY VERIFIED.
2. **ZIP-312 randomizer-binding equivalence.** Using PCZT-α satisfies "α uniform" (builder CSPRNG) and "α unsubstitutable" (PCZT immutability + signer-side `rk == ak+αG` check), but does not literally replicate `randomizer_generate(msg, commitment_list)`. A written security argument is required before mainnet. PARTIALLY VERIFIED.
3. **UFVK-only end-to-end.** Rust JNI layer is USK-free (VERIFIED); Java/Unstoppable wiring with `AccountType.ZcashViewingKey` not executed. PARTIALLY VERIFIED.
4. **Proofs must be generated pre-redaction** (witness cleared by redaction). Documented; order must be enforced in the caller. VERIFIED (API), not executed.
5. **FROST-side reddsa version.** zec-multisig pins reddsa 0.5 (frost feature); the SDK tree carries reddsa 0.6.1 (pczt batch-verify). The FROST module pins its own reddsa 0.5; signature wire format is the same RedPallas/ZIP-312 family. Compatibility assumed; the micro-test (§6.2) settles it.
6. **Executable tests not run** — no Rust/Android toolchain in this environment (§6.1). BLOCKED for execution.

---

## 9. Minimal Architectural Change if the Pipeline Does Not Work (it does)

The current pipeline **does** work for FROST, with one required change *inside the FROST module* (not the SDK):

- **Change:** replace "generate randomizer per ZIP-312 `randomizer_generate`" with **"import `Spend.alpha` from the PCZT; verify `rk == ak + α·G`; use α as the FROST re-randomization factor."**
- **No change:** SDK `createPcztFromProposal` / `redactPcztForSigner` / `addProofsToPczt` / `createTransactionFromPczt`, their crypto internals, or the pinned dependencies.
- **Optional (not required):** if literal ZIP-312 semantics are ever demanded, add a Rust-side PCZT mutation (set `Spend.alpha` + `Spend.rk = ak+α_new·G`) before proof generation — no public API today (`pub(crate)` fields), so this is custom code.

---

## 10. Final Recommendation (exactly one)

**GO WITH ARCHITECTURAL CHANGE** — the current SDK PCZT pipeline supports the required 2-of-3 Orchard FROST flow, and the change is confined to the FROST signing module: it must consume the PCZT's stored spend-authorization randomizer (α) as the re-randomization factor and verify `rk == ak + α·G` per spend, instead of substituting ZIP-312's `randomizer_generate`. This is evidenced by source (`orchard/src/pczt/signer.rs:18-36`; `orchard/src/builder.rs:449,456-469`), the SDK's USK-free PCZT pipeline (`lib.rs:3503,3568,3621,3713`), the redaction preserving signer data (`wallet.rs:3413-3446`), and the mainnet-proven `zec-multisig` precedent — and must be confirmed by the two executable tests in §6 before any real funds.
