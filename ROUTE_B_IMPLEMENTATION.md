# ROUTE_B_IMPLEMENTATION — Funded NU6.3 Testnet Execution (status)

**Date:** 2026-12-19
**Scope:** Route B — fund a FROST-owned Testnet address, build a NU6.3/NU8 transaction, broadcast,
confirm. **No funds obtained; broadcast not attempted** (per instruction). Everything that can be
done offline was done and verified.
**Route C and Route D are reused unchanged.**

## Stage 1 — Pre-flight verification — PASS

1. **28/28 → now 29/29 tests pass** (`cargo test`), Route C's 21 preserved.
2. `route-d-tx.bin` present: **9 165 bytes**, parses as a v5 Orchard transaction.
3. **Independent ZIP-244 TXID recomputation** (`tests/route_b_verify.rs`): parse the wire bytes
   (`Transaction::read`), derive the txid via the official ZIP-244 `TxIdDigester`, and re-serialize:
   ```
   [independent txid] ded8dbbcd5cad0e693584f5f61ce145e74e9e17da08042a77e5c1b4b59cda973
   [ok] txid verified independently and stable (ZIP-244)
   ```
4. Matches the extraction's txid `ded8dbbc…` exactly; round-trip stable.
5. **Why txid == shielded sighash:** for a fully-shielded v5 transaction (no transparent/sapling
   inputs) the ZIP-244 `ZcashTxHash_` digest used for the txid (`TxIdDigester`) and for the
   `SignableInput::Shielded` sighash coincide — the sighash-specific transparent digests are empty,
   so both reduce to the same digest over the Orchard bundle. Empirically confirmed: the FROST
   signature (made over the `Signer::shielded_sighash()` value `ded8dbbc…`) was verified by
   `TransactionExtractor::extract` against the transaction's shielded sighash, which equals the
   independently recomputed txid. **TXID is confirmed → the gate to proceed is open.**

## Stage 2 — NU6.3 / NU8 context

- **Active Testnet consensus branch:** NU8 — testnet activation heights (from
  `zcash_protocol::consensus`): NU6.3 = 4 134 000, NU7 = 4 465 026, **NU8 = 4 726 000**; branch id
  `0x42E13092`. A fresh Testnet transaction today is **v6 at NU8**.
- **Correct Orchard circuit:** `route_d::circuit_for` maps NU6.3/NU7/NU8 → **`PostNu6_3`** (the
  secure circuit with the `disableCrossAddress` constraint), NU6.2 → `FixedPostNu6_2`, NU5..NU6.1 →
  `InsecurePreNu6_2`. So a NU6.3/NU8 PCZT is proven with the secure circuit automatically.
- **Not reusing the NU5 PCZT:** the Route C/D artifacts are v5 at NU5 (`InsecurePreNu6_2`); they
  are **not** branch-retargeted. A NU6.3 transaction must be built fresh by the SDK harness at
  NU8 heights (real v6/Ironwood bundle, real anchor/witness/tree) with a funded note.
- **Status: BLOCKED (funding).** Building a real NU8 testnet PCZT requires a spendable note at the
  FROST vault address (TAZ). The harness *can* be configured to a NU6.3+ network (see
  `create_pczt_supports_ironwood_output`), but without funds this yields only a regtest artifact,
  not the Testnet transaction Route B targets.

## Stage 3 — FROST signing (Route C, unchanged) — DONE (on the NU5 artifact)

- `split_sign::split_and_sign_pczt` splits the wallet `ask` 2-of-3 (`reddsa 0.5.2 keys::split`),
  FROST-signs each real Orchard spend with its PCZT `alpha`, aggregates, applies via
  `pczt::roles::low_level_signer`; `apply_signature` re-verifies each signature under `rk`.
- No seed/ask/shares logged (disposable ask was shredded after use). Route C code untouched.
- The same code path will sign the NU6.3/NU8 PCZT once it exists (no change needed).

## Stage 4 — Proof + extraction (Route D) — DONE (on the NU5 artifact)

- `route_d::prove_and_extract`: real Orchard Halo2 proof (`InsecurePreNu6_2` for the NU5 test PCZT),
  official `TransactionExtractor` extraction, which **verifies the bundle** (proofs + spend-auth
  signatures + binding). Result: 9 165-byte valid transaction; txid independently confirmed (Stage 1).
- For a NU6.3/NU8 PCZT the same function builds/uses `PostNu6_3` (secure) automatically.

## Stage 5 — Testnet broadcast — BLOCKED (no funds / no node), not attempted

Per instruction, no funds were obtained and no financial action taken. To execute once funding is
provided and broadcast is authorized:
1. Confirm the FROST vault address belongs to the group (derive the UA from the group FVK; a note
   there is spendable only by a quorum).
2. Fund it with TAZ (faucet / operator) and confirm the balance via lightwalletd.
3. Build a fresh PCZT at NU8 (v6/Ironwood) for that note — **not** the NU5 artifact.
4. `split_sign::split_and_sign_pczt` (2-of-3) → `route_d::prove_and_extract` (PostNu6_3).
5. Broadcast the serialized tx via a supported node/lightwalletd (`SendTransaction` / `pczt send`).
6. Record the network-returned txid, wait for the block, confirm inclusion.

**No TXID from the network and no block confirmation exist yet. These are the only unmet items of the
Route B completion criterion.**

## Stage 6 — Summary

| Item | Status |
|---|---|
| NU6.3/NU8 compatibility (branch + circuit mapping) | **verified** (`PostNu6_3` for NU8; heights confirmed) |
| Independent ZIP-244 TXID verification | **PASS** (`ded8dbbc…`, round-trip stable) |
| FROST signing (Route C) | **DONE** (on the NU5 artifact; code ready for NU8) |
| Proof verification (Route D) | **DONE** (real Halo2 proofs; extractor verified bundle) |
| Extraction → valid transaction | **DONE** (9 165-byte v5 tx, locally valid) |
| Broadcast response | **NOT DONE** (blocked: no TAZ / no node) |
| Block confirmation | **NOT DONE** |

**The project is NOT fully complete**: the criterion requires Testnet broadcast + TXID + block
confirmation. Those await funding and broadcast authorization. Nothing was committed or pushed; the
NU5 artifacts and Route C/D are preserved; the disposable test `ask` was shredded.

### Remaining constraints
- **Funding:** a FROST-owned Testnet address needs TAZ; not obtained.
- **Node:** a lightwalletd/Zebra endpoint for submission and confirmation (reachable endpoint known,
  not wired for signed submission here).
- **Android runtime:** Stage B (WalletKit) still needs SDK/NDK/Gradle (see `ROUTE_D_BLOCKERS.md`).
