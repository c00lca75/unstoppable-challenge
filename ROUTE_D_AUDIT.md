# ROUTE_D_AUDIT — Real Orchard PCZT → proofs → valid transaction

**Date:** 2026-12-19
**Scope:** audit before Route D implementation. No FROST core changes.

## 1. Project layout

```
/home/cabbit/Projects/frost-unstoppable/
  frost-core/                     # Rust crate (FROST core + UniFFI + Route C/D)
    src/{lib,curve,ceremony,vault,pczt,sign,split_sign,route_d,nonces,error,uniffi_api}.rs
    tests/{dkg,pczt,signing,security,uniffi_api,real_pczt,route_d_inspect*,route_d}.rs
    Cargo.toml / Cargo.lock
  walletkit-patch/...             # Stage B Kotlin (uncompiled)
  test-pczt.bin                   # real Orchard PCZT from SDK harness (4 967 B)
  test-pczt-frost-signed.bin      # FROST-signed (Route C) (5 031 B)
  *.md                            # reports
```

## 2. Revisions (verified)

| Component | Version / rev |
|---|---|
| `pczt` crate | git `horizontalsystems/librustzcash` rev `193a8d49d33fd1a80b2fe88431f8dcfec16f934b` |
| `orchard` | 0.16.0 (crates.io) |
| `reddsa` (FROST) | 0.5.2 (`features=["frost"]`) — `PallasBlake2b512` |
| `frost-core` / `frost-rerandomized` | 3.0.0 |
| `pasta_curves` | 0.5.2 (FROST) / 0.6.4 (orchard) — byte boundary only |
| Unstoppable SDK (harness) | the same fork repo `hs-librustzcash` @ `193a8d49` |

## 3. Route C state (assumed, verified)

- `test-pczt.bin`: real PCZT, **2 Orchard actions / 2 spends**, anchor + witnesses + fvk + alpha present.
  - spend[0]: signed (dummy/real already signed by builder), spend[1]: real, unsigned at export.
- `split_sign::split_and_sign_pczt` splits the wallet `ask` 2-of-3 (`reddsa 0.5.2 keys::split`),
  FROST-signs each real spend with its PCZT `alpha`, applies via
  `pczt::roles::low_level_signer`, and `apply_signature` re-verifies under `rk`. Result:
  `test-pczt-frost-signed.bin`, both spends `signed=true`, **witness retained**.

## 4. Audit inspection (executed)

`pczt::inspect_pczt` on both files:

```
[inspect]        orchard_anchor=true actions=2 spends=2
  spend[0] witness=true alpha=true fvk=true signed=true
  spend[1] witness=true alpha=true fvk=true signed=false
[inspect signed] actions=2 spends=2
  spend[0] witness=true alpha=true fvk=true signed=true
  spend[1] witness=true alpha=true fvk=true signed=true
```

→ The signed PCZT carries **anchor + witnesses + fvk + signatures**, i.e. everything the
Orchard prover and extractor need. Proving is **self-contained** (no wallet DB).

```
[branch] tx_version=5 consensus_branch_id=0xc2d6d0b4   # NU5
```

## 5. Exact APIs for proof generation and extraction (verified in source)

### Proof generation — `pczt::roles::prover`
- `Prover::new(pczt: Pczt) -> Prover`
- `Prover::requires_orchard_proof() -> bool`, `requires_ironwood_proof()`, `requires_sapling_proofs()`
- `Prover::create_orchard_proof<R: Rng+CryptoRng>(self, rng: R, pk: &orchard::circuit::ProvingKey) -> Result<Self, OrchardError>`
  (`pczt/src/roles/prover/orchard.rs:10`). Requires `AnchorRequirement::Required`, checks
  witnesses root to the anchor (`verify_witnesses_root_to_anchor`).
- `Prover::finish() -> Pczt` (proofs applied).
- Proving key: `orchard::circuit::ProvingKey::build(OrchardCircuitVersion) -> ProvingKey`
  (`orchard/src/circuit.rs:1128`); verifying key `orchard::circuit::VerifyingKey::build(...)`
  (`:1089`).

### Extraction — `pczt::roles::tx_extractor`
- `TransactionExtractor::new(pczt: Pczt) -> Self`
- `.with_orchard(&orchard::circuit::VerifyingKey) -> Self` (optional; required to verify an
  Orchard bundle)
- `.extract<R: Rng+CryptoRng>(self, rng) -> Result<Transaction, Error>`
  (`pczt/src/roles/tx_extractor/mod.rs:74`): assembles the tx, applies the binding signature,
  and **verifies** the Sapling/Orchard bundles (proofs + spend-auth sigs + binding) before
  returning a `zcash_primitives::transaction::Transaction`.
- Result API: `Transaction::txid() -> TxId` (`zcash_primitives/src/transaction/mod.rs:973`),
  `Transaction::write<W: Write>(&self, w)` (`:1196`). No wallet DB needed.

### SDK's `extract_and_store_transaction_from_pczt` (NOT used offline)
- `zcash_client_backend/src/data_api/wallet.rs:3587`. It uses
  `SpendFinalizer::new(pczt).finalize_spends()`, requires SDK-proprietary proposal info, and a
  `WalletWrite+WalletCommitmentTrees` DB to *store* notes. This is the Android path; the
  offline Route D uses `TransactionExtractor` instead (same cryptographic verification, no DB).

### Circuit version mapping (verified)
`orchard::bundle::BundleVersion::circuit_version()` (`orchard/src/bundle.rs:133`):
`InsecureV1 → InsecurePreNu6_2`, `V2 → FixedPostNu6_2`, `V3 → PostNu6_3`.
By branch id: NU6.3+/NU7/NU8 → `PostNu6_3`; NU6.2 → `FixedPostNu6_2`; **NU5..NU6.1 →
`InsecurePreNu6_2`**. Our test PCZT is NU5 (v5) → `InsecurePreNu6_2` is the matching circuit for
this historical branch.

## 6. Is the current PCZT sufficient for proof generation?

**Yes.** It has real anchor + witnesses + note data + fvk. The prover verifies the witness→anchor
consistency and produces real Halo2 proofs. No extra data is missing; the anchor is the real one
from the harness chain state (not synthetic).

## 7. Architecture chosen (Route D)

```
test-pczt-frost-signed.bin (Route C: FROST-authorized, witness+anchor)
        │  route_d::prove_and_extract(bytes)
        ▼
Prover::create_orchard_proof(rng, ProvingKey::build(circuit))
        ▼
TransactionExtractor::new(proved).with_orchard(&vk).extract(rng)   ← official role
        ▼
Transaction { txid, bytes }   # real, locally valid Orchard transaction
        ▼
(Testnet broadcast — BLOCKED: needs TAZ + node; see ROUTE_D_BLOCKERS.md)
```

No new transaction builder; the FROST core (Route C) is unchanged.

## 8. Open risks

1. **Circuit/branch mismatch for a NU5 test PCZT** → uses `InsecurePreNu6_2` (historical). For a
   production/mainnet tx the harness must build at NU6.3+ so `PostNu6_3` (secure) is used.
2. **Proving cost** — `ProvingKey::build` + proving can take seconds; done once in tests.
3. **Testnet broadcast** requires funds + node; out of scope for the offline proof/extraction.
