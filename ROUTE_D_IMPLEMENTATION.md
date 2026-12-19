# ROUTE_D_IMPLEMENTATION — Real Orchard transaction from a FROST-authorized PCZT

**Status:** implemented and executed offline. Real Halo2 proofs generated; official PCZT
extractor produced a valid Orchard transaction. **Testnet broadcast: BLOCKED** (see
`ROUTE_D_BLOCKERS.md`).
**Route C untouched** (FROST core unchanged); Route D only proves and extracts.

## 1. What was implemented

- `frost-core/src/route_d.rs` — `prove_and_extract(pczt_bytes) -> ExtractedTransaction`:
  1. parse the PCZT (`pczt::Pczt::parse`);
  2. map the branch id to the Orchard circuit version (`circuit_for`);
  3. `Prover::create_orchard_proof(rng, &ProvingKey::build(circuit))` — real Halo2 proof;
  4. `TransactionExtractor::new(proved).with_orchard(&VerifyingKey::build(circuit)).extract(rng)`
     — official extraction, which assembles the tx, applies the binding signature, and
     **verifies the Orchard bundle** (proofs + spend-auth signatures + binding) before returning;
  5. `tx.txid()` + `tx.write()` → txid and serialized transaction bytes.
- Cargo features added: `pczt` → `["orchard","signer","prover","tx-extractor"]`;
  `orchard` → `+ "circuit"` (Halo2). Added `rand10 = "0.10"` (the PCZT crate uses
  `rand_core::Rng` from rand 0.10; the prover/extractor take `UnwrapErr(SysRng)`).
- Tests: `tests/route_d.rs` (`route_d_real_orchard_proofs`, `route_d_pczt_extraction`,
  `route_d_transaction_validation`, `route_d_testnet_broadcast`) plus audit inspectors
  (`route_d_inspect`, `route_d_inspect_signed`, `route_d_branch`).

No new transaction builder: extraction uses the SDK's own `pczt::roles::tx_extractor`.

## 2. Exact sequence executed

```
test-pczt-frost-signed.bin        # Route C: FROST-authorized, witness+anchor present
  → Pczt::parse
  → Prover::create_orchard_proof(UnwrapErr(SysRng), &ProvingKey::build(InsecurePreNu6_2))
  → TransactionExtractor::new(proved).with_orchard(&VerifyingKey::build(...)).extract(UnwrapErr(SysRng))
  → Transaction { txid, write(bytes) }
```

## 3. Results (executed)

```
PASS: real Orchard proofs generated; circuit=InsecurePreNu6_2 (NU5..NU6.1); tx=9165 bytes
PASS: extracted txid=ded8dbbcd5cad0e693584f5f61ce145e74e9e17da08042a77e5c1b4b59cda973 (9165 bytes)
PASS: transaction locally validated (extractor verified bundle)
BLOCKED BY ENVIRONMENT: Testnet broadcast requires TAZ + node; not attempted.
```

- **Real Orchard Halo2 proofs:** YES (via the real orchard circuit for the PCZT's branch).
- **PCZT extraction:** YES, via the official `TransactionExtractor`.
- **Valid Orchard transaction:** YES locally — the extractor verified the bundle (proofs +
  spend-auth signatures + binding signature) before returning; 9 165-byte tx.
- **TXID:** `ded8dbbcd5cad0e693584f5f61ce145e74e9e17da08042a77e5c1b4b59cda973`.
- **On-chain confirmation:** NO (not broadcast; see blockers).

Artifact: `route-d-tx.bin` (9 165 bytes), `test-pczt-frost-signed.bin`, `test-pczt.bin`.

## 4. Test suite

```
cargo test
# dkg 5 · pczt 3 · real_pczt 1 · route_d 4 · route_d_branch 1 · route_d_inspect 1
# · route_d_inspect_signed 1 · security 6 · signing 3 · uniffi_api 3   = 28 passed, 0 failed
```

Route C's 21 tests are preserved and still pass. The 4 Route D tests distinguish
PASS / BLOCKED BY ENVIRONMENT / FAIL; the broadcast test reports BLOCKED explicitly and does
not fake a pass.

## 5. Circuit/branch note

The test PCZT is **v5 at the NU5 branch** (0xc2d6d0b4), so its matching Orchard circuit is
`InsecurePreNu6_2` (historical, pre-NU6.2). Proof and extraction are internally consistent
(proved and verified with the same circuit). For a production/mainnet transaction the harness
must build the PCZT at **NU6.3+** so the secure `PostNu6_3` circuit is used; `route_d::circuit_for`
already maps NU6.3/NU7/NU8 → `PostNu6_3`.

## 6. What is NOT done

- **Testnet broadcast + confirmation** — blocked (no TAZ at a FROST-owned address, no node).
- **Android WalletKit compile** — blocked (no Android SDK/NDK/Gradle in this environment).
- Nothing committed or pushed.
