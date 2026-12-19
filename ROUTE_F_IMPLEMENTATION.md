# ROUTE_F_IMPLEMENTATION — Shared Vault Wallet (testnet)

**Date:** 2026-12-19
**Baseline:** Routes C/D (real PCZT + FROST + Halo2 + extraction) and Route E
(Android APK running the FROST core via UniFFI).
**Deliverable:** a real, multi-screen **testnet** Shared Vault wallet that syncs
with public `lightwalletd`, builds real Orchard PCZTs, and drives the full FROST
signing flow. It is **not** the Unstoppable Wallet app (see `ROUTE_F_AUDIT.md`).

---

## 1. What was built

### 1.1 Rust wallet layer (`frost-core/src/wallet_api.rs`, feature `wallet`)

New crate feature `wallet` (off by default, so the existing test suite and
Route C/D behaviour are unchanged) adds:

| Capability | Implementation |
|---|---|
| Network | `zcash_client_backend` lightwalletd gRPC client (tonic + rustls/ring, webpki roots) |
| Wallet DB | `zcash_client_sqlite` at the **same librustzcash revision** as the PCZT crate (`193a8d49`) |
| Account | Orchard FVK imported as a view-only UFVK account, Orchard-only unified address |
| Sync | `zcash_client_backend::sync::run` over real compact blocks (180 s timeout) |
| Balance | `WalletDb::get_wallet_snapshot` (real confirmed/spendable values) |
| History | `v_transactions` view (real rows; empty for an empty vault) |
| Send | `propose_transfer` (ZIP-317 fees) → `create_pczt_from_proposal` → real `pczt::Pczt` |
| Sign apply | per-action signature application through the PCZT low-level signer, which re-verifies against `rk` |
| Participant ids | package/aggregation keyed by explicit participant ids (01+03 works, not just 01+02) |
| Prove/extract | Route D `prove_and_extract` exported to the app (`ExtractedTx`) |
| Broadcast | `SendTransaction` gRPC (only after explicit UI confirmation) |
| Share backup | Argon2id (19 MiB, t=2) + XChaCha20-Poly1305, magic `ZKFSHARE1` as AAD |

New FFI (UniFFI) surface:

| Function / record | Purpose |
|---|---|
| `walletCreateDb(path)` | create/migrate the SQLite wallet DB |
| `walletImportVault(path, fvk, name, server)` → `VaultAccount` | import UFVK, real `GetTreeState` birthday (tip−20), UA derivation |
| `walletSync(path, server)` → `SyncStatus` | real sync + snapshot |
| `walletStatus(path)` → `SyncStatus` | offline snapshot |
| `walletHistory(path)` → `Vec<TxRow>` | real history rows |
| `walletProposePczt(path, addr, zat)` → `PcztProposal` | real proposal + PCZT + sighash + per-spend alpha/rk |
| `applySpendSignature(pczt, sighash, index, sig)` | verified application of one aggregated signature |
| `proveAndExtract(pczt)` → `ExtractedTx` | Halo2 proofs + official extractor + txid |
| `walletBroadcast(tx, server)` | submit to lightwalletd |
| `walletServerInfo(server)` → `ServerInfo` | `GetLightdInfo` health check |
| `validateAddress`, `addressKind`, `parseZec`, `defaultServer` | UI helpers |
| `shareExport(share, passphrase)` / `shareImport(bytes, passphrase)` | encrypted participant backups |
| `proveAndExtract`, `ExtractedTx` | Route D exposed to Kotlin |

### 1.2 Android app (`android/`, plain Views, Material 3 dark)

| Screen | Real behaviour |
|---|---|
| Welcome | detects existing vault; create / join / restore |
| Create | real 2-of-3 DKG (Rust), viewing material, DB import, initial sync; optional second share on device (test cosigner) |
| Join | SAF file picker + passphrase → decrypt participant share |
| Restore | Orchard FVK restore (view-only) |
| Dashboard | real balance, real sync height/progress, UA, threshold, local/remote participants |
| Receive | UA + **real QR** (zxing), copy, raw Orchard receiver |
| Send | address/amount validation → real proposal → review (fee, spends, sighash) → FROST sign → Halo2 → extract → confirm → broadcast |
| History | real `v_transactions` rows (honest empty state) |
| Participants | threshold, local/remote shares, encrypted backup export/import |
| Signing | local signing capacity, nonce policy, session log (public metadata only) |
| Settings | server URL, real `GetLightdInfo`, delete wallet |
| Diagnostics | Route E DKG / FVK / FROST sign primitives (kept, not removed) |

Navigation is a single-activity router with programmatic views; the UI is dark,
minimal and uses no fake data.

---

## 2. Data storage

```
filesDir/wallet/account.json      public account data (FVK, UA, participants, threshold, birthday)
filesDir/wallet/wallet.db         SQLite wallet DB (view-only UFVK; no spending key)
filesDir/wallet/shares/<id>.bin   participant share blob (Argon2id+XChaCha20)
SharedPreferences zkf_wallet      wrap secret sealed by Android Keystore; signing log (public)
```

The wrap secret is a random 256-bit value; the share blob is encrypted in Rust
with that secret; the secret itself is AES-256-GCM sealed by a non-exportable
Android Keystore key (`zkf_local_wrap_v1`). Nothing secret is stored in plain
preferences.

---

## 3. Send pipeline (implemented)

1. `validateAddress` / `parseZec` in the UI.
2. `walletProposePczt`: real input selection over synced notes, ZIP-317 fee,
   `create_pczt_from_proposal` → PCZT bytes + shielded SIGHASH + per-spend
   `alpha`, `rk`, nullifier.
3. Kotlin creates **fresh** `Signer` objects per spend/session (new nonces per
   `alpha`), commits, builds the package, signs, calls `verifyShare` for every
   share, aggregates, checks `verifyFinal(rk)`.
4. `applySpendSignature` places each aggregated signature; the PCZT signer
   re-verifies it against the spend's `rk`.
5. `proveAndExtract`: real Orchard Halo2 proof + official transaction extractor.
6. Explicit confirmation, then `walletBroadcast`.

With a zero balance step 2 fails honestly:
`Insufficient balance (have 0, need 20000 including fee)`.

---

## 4. Build and run

```bash
# native library (x86_64 emulator)
ABIS=x86_64 ./android/build_native.sh        # cargo ndk ... --features wallet
# APK
./android/build_apk.sh                       # -> app/build/outputs/apk/debug/app-debug.apk
# emulator (AVD "frost", Android 14, KVM)
$ANDROID_SDK_ROOT/emulator/emulator -avd frost -no-window -no-audio -accel on &
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.frostun.wallet/.MainActivity
```

Host smoke test of the wallet path (real network):

```bash
cd frost-core && cargo run --features wallet --example wallet_smoke
```

Observed:

```
vault ak       = 136d05129e540bf769db4cc25d2525c2
unified address= utest12j4673dm58ahcnh8zf7vvg0xpj0xgdw5utvlyzuhqjc2km0qmxncff9az4pd0kh24ykvqh5geself3ygufhg2lqhaf56j0pe7v360v37
birthday       = 4760162
sync: tip=4760182 scanned=4760182 balance=0 spendable=0 synced=true
propose on empty wallet rejected (expected): wallet: Insufficient balance (have 0, need 20000 including fee)
```

---

## 5. What is real vs. what is blocked

**Real and verified**

- DKG 2-of-3, FVK/address derivation, FROST signing and verification (device).
- lightwalletd sync, wallet DB, heights, balance 0, empty history (device + host).
- PCZT proposal path executes and fails only on balance.
- Share backup encryption/decryption, wrong-passphrase and tamper rejection.
- On-device encrypted backup export to Downloads and re-import (real file).
- PCZT signature application rejects invalid signatures.
- Restart persistence of the vault and sealed shares.

**Blocked / not done**

- **End-to-end send** with real notes: no testnet funds (out of scope: no faucet,
  no self-funding). Code path is implemented and compiles; not executed past
  "insufficient balance".
- **Broadcast**: never executed (no transaction to send).
- **Networked multi-device DKG / signer coordination**: the FFI DKG is in-process
  (a thin extension of the same frost-core DKG). The app can keep one or two
  shares on the device; a real deployment needs a networked ceremony and
  signer transport. This is stated in the UI and docs.
- **Unstoppable Wallet integration**: not achieved (see `ROUTE_F_AUDIT.md`).
- Wallet DB is not additionally encrypted at rest; it holds viewing data only,
  no spending key.
- A broadcast transaction is not recorded back into the wallet DB (`extract_and_store_transaction_from_pczt`
  is not wired into the send flow yet), so local history would rely on chain rescan.
- The wallet DB is not updated on send until the chain is scanned.

---

## 6. File map (Route F)

```
frost-core/src/wallet_api.rs          wallet FFI (sync, PCZT, broadcast, backups)
frost-core/src/uniffi_api.rs          + ExtractedTx/prove_and_extract, share parts
frost-core/tests/wallet.rs            7 wallet integration tests
frost-core/examples/wallet_smoke.rs   host network smoke test
android/app/src/main/java/io/frostun/wallet/
    MainActivity.kt                   router + all wallet screens
    Store.kt                          Keystore sealing, account/share persistence
    DiagnosticsActivity.kt            Route E primitives (kept)
android/app/src/main/jniLibs/x86_64/libfrost_core_prototype.so
artifacts/android/frost-wallet-route-f-debug.apk
artifacts/android/f01…f15*.png        emulator evidence
```
