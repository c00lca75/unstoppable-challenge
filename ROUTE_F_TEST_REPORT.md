# ROUTE_F_TEST_REPORT — Shared Vault Wallet

**Date:** 2026-12-19
**Device:** Android Emulator, AVD `frost`, Android 14 (API 34), x86_64, KVM (headless)
**APK:** `artifacts/android/frost-wallet-route-f-debug.apk` (20 731 910 bytes)
**Native:** `libfrost_core_prototype.so` (22 433 320 bytes, `--features wallet`)

---

## 1. Rust test suite

| Run | Result |
|---|---|
| `cargo test` (baseline, Route C/D) | **29 / 29 passed** |
| `cargo test --features wallet` | **36 / 36 passed** (29 + 7 wallet) |

Wallet tests (`frost-core/tests/wallet.rs`):

| Test | What it proves | Result |
|---|---|---|
| `encrypted_share_backup_roundtrip` | backup restores identifier, group key, verifying share; blob is ciphertext | PASS |
| `wrong_passphrase_is_rejected` | AEAD authentication | PASS |
| `tampered_backup_is_rejected` | one-bit tamper fails | PASS |
| `two_restored_shares_can_sign` | restored shares produce a valid 2-of-3 signature under `rk` | PASS |
| `local_wallet_db_initializes_and_reports_empty_state` | real SQLite schema, zero balance | PASS |
| `pczt_signer_rejects_an_invalid_spend_signature` | bogus signature rejected by the PCZT signer | PASS |
| `signing_with_non_consecutive_participants_uses_explicit_ids` | shares 01+03 sign correctly (real bug fixed) | PASS |

---

## 2. Real network sync (host smoke test)

`cargo run --features wallet --example wallet_smoke`:

```
vault ak       = 136d05129e540bf769db4cc25d2525c2
unified address= utest12j4673dm58ahcnh8zf7vvg0xpj0xgdw5utvlyzuhqjc2km0qmxncff9az4pd0kh24ykvqh5geself3ygufhg2lqhaf56j0pe7v360v37
birthday       = 4760162
sync: tip=4760182 scanned=4760182 balance=0 spendable=0 synced=true
status: tip=4760182 scanned=4760182
history rows   = 0
propose on empty wallet rejected (expected): wallet: Insufficient balance (have 0, need 20000 including fee)
```

This is a real `lightwalletd` sync (TLS, compact blocks, trial decryption,
commitment-tree data) against `testnet.zec.rocks:443`.

---

## 3. Android / emulator evidence

### 3.1 Install and launch

- `adb install -r app-debug.apk` → `Success`
- App opens with no crash; no `UnsatisfiedLinkError` / JNA error.
- Release-only `FLAG_SECURE` disabled in the debuggable build so the evidence
  below can be captured.

### 3.2 Vault creation and sync

1. `Create shared vault` → `Run DKG and create vault`.
2. Real DKG 2-of-3 in Rust, viewing material, DB import, sync.
3. Dashboard: `0 ZEC`, `Synced · block 4760187`, real `utest1…` UA,
   `Threshold 2 of 3`, `● 01 ● 02 ○ 03`.
4. Re-sync after restart advanced to `4760194`, later to `4760214`, and on the
   final build to `4761466` (real incremental sync).
5. Vault and sealed shares survived reinstall/restart: the Welcome screen
   offered `Open vault`.

### 3.3 lightwalletd health check

Settings → `Test server`:

```
chain: test
version: v0.7.0
height: 4760195
server: https://testnet.zec.rocks:443
```

### 3.4 Send flow (honest rejection)

Send → real address + `0.0001 ZEC` → `Review transaction` →
`walletProposePczt` performs real note selection and fails only on balance:

```
Operation failed
Insufficient balance (have 0, need 20000 including fee)
```

No fake inputs, no fake signature, no fake broadcast.

### 3.5 Encrypted backup export / import (on device)

Participants → Export backup for participant 01 → passphrase → SAF save:

```
/sdcard/Download/zkf-participant-01-backup.json   1 299 bytes
keys: account, participant, share, v
share: base64, 439 bytes decoded, magic ZKFSHARE1 (AEAD ciphertext)
```

Participants → Add / import participant share → same file + passphrase → import
succeeded and the vault re-synced (block `4760214`). Wrong-passphrase and
tamper rejection are covered by Rust tests.

### 3.6 FROST primitives (Diagnostics screen)

DKG → Orchard view → 2-of-3 sign, on the Route F APK:

```
[FROST sign] OK in 105 ms
verifyShare(signer0) = true
verifyShare(signer1) = true
aggregated signature = 64 bytes
final signature verifies under rk: true
RESULT: PASS
```

---

## 4. Screenshots

| File | Content |
|---|---|
| `f01_welcome.png` | Welcome, existing vault detected |
| `f02_create.png` | Create vault (DKG explanation, cosigner option) |
| `f02_dashboard_restored.png` | Dashboard right after restart (not synced yet) |
| `f03_dashboard_synced.png` | Dashboard: `0 ZEC`, `Synced · block 4760194`, UA, 2-of-3 |
| `f05_receive.png` | UA + real QR + raw Orchard receiver |
| `f06_history.png` | History, honest empty state |
| `f07_participants.png` | Participants, local/remote, backup actions |
| `f08_signing.png` | Signing capacity + nonce policy + session log |
| `f09_settings.png` | Settings (server, danger zone) |
| `f10_server_info.png` | Real lightwalletd `GetLightdInfo` |
| `f11_send_form.png` | Send form |
| `f12_send_insufficient.png` | Real `Insufficient balance` rejection |
| `f13_diagnostics_dkg.png` | Diagnostics DKG |
| `f14_diagnostics_vault.png` | Diagnostics FVK/address |
| `f15_diagnostics_sign.png` | FROST 2-of-3 → `RESULT: PASS` |
| `f16_backup_save.png` | SAF save of the encrypted participant backup |
| `f17_backup_imported.png` | Dashboard after on-device backup import + re-sync (block 4760214) |
| `f18_final_dashboard.png` | Final APK, live sync at block 4761466 |

Route E baseline screenshots (`01_launch.png` … `04_sign.png`) are preserved.

---

## 5. Not tested (and why)

| Item | Status | Reason |
|---|---|---|
| End-to-end send with real notes | BLOCKED | vault holds 0 testnet ZEC; no faucet/self-funding allowed |
| Broadcast to testnet | BLOCKED | no signed transaction to broadcast |
| SAF backup export/import through the UI | PASS | file written to Downloads (1 299 B) and re-imported on device |
| Multi-device DKG / remote cosigner | NOT IMPLEMENTED | in-process DKG only (documented) |
| Unstoppable Wallet integration | NOT ACHIEVED | see `ROUTE_F_AUDIT.md` |
| Mainnet | NOT IMPLEMENTED | wallet layer is testnet-only by constant |

---

## 6. Reproduce

```bash
# tests
cd frost-core
cargo test                       # 29
cargo test --features wallet     # 36
cargo run --features wallet --example wallet_smoke

# android
cd ..
ABIS=x86_64 ./android/build_native.sh
./android/build_apk.sh
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.frostun.wallet/.MainActivity
```
