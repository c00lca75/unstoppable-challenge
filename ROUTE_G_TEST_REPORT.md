# ROUTE_G_TEST_REPORT — True Distributed FROST 2-of-3

**Date:** 2026-12-19
**Devices:** three Android 14 (API 34) x86_64 emulators (`frost`, `frost2`,
`frost3`) with KVM, plus a relay on the host.
**APK:** `artifacts/android/frost-wallet-route-g-debug.apk` (20 904 622 bytes)
**Native:** `libfrost_core_prototype.so` with the `wallet` feature.

---

## 1. Rust test suite

| Run | Result |
|---|---|
| `cargo test` (baseline, Route C/D) | **29 / 29 passed** |
| `cargo test --features wallet` | **37 / 37 passed** (29 + 7 wallet + 1 distributed) |

New distributed test (`frost-core/tests/distributed.rs`), over **real TCP**:

```
distributed_dkg_then_two_of_three_signing ... ok
```

It verifies:

1. three independent threads run `dkg_run` (participants 1, 2, 3) against a
   local relay and derive an **identical group key**;
2. every participant derives the **same deterministic FVK/address**;
3. participants 01 and 02 produce a 64-byte threshold signature while
   participant 03 is not started at all;
4. the signature verifies under the group key.

The relay in the test only ever handles ciphertext for round-2 packages (the
`dkg_run` code path is the same one used on Android).

---

## 2. Three-device demonstration

### 2.1 Setup

- Relay: `zkf-relay 0.0.0.0:9735` on the host; emulators reach it at
  `10.0.2.2:9735`.
- APK installed on all three; app data cleared; participant slots selected
  manually: 01 on `emulator-5554`, 02 on `emulator-5556`, 03 on `emulator-5558`.
- Same room passphrase (`<demo-room-passphrase>`) typed on every device.

### 2.2 Distributed DKG result

After the ceremony each device independently showed:

| Device | Local share | Threshold | Group key `ak` | Unified address |
|---|---|---|---|---|
| A (01) | `● 01` | 2 of 3 | `840df12cacd55a741e26f5ee1e0f2343…` | `utest19mc6s96…xqz` |
| B (02) | `● 02` | 2 of 3 | `840df12cacd55a741e26f5ee1e0f2343…` | `utest19mc6s96…xqz` |
| C (03) | `● 03` | 2 of 3 | `840df12cacd55a741e26f5ee1e0f2343…` | `utest19mc6s96…xqz` |

- Each device reports **1 signer on device** and `TESTNET · DISTRIBUTED`.
- The address is identical because the viewing material is derived
  deterministically from `ak` and the public room id.
- Each device syncs the same view-only account with lightwalletd (device A
  showed `Synced · block 4761926`; balance 0 ZEC — nothing is faked).

### 2.3 2-of-3 signing with the third device offline

Device C was **powered off** (`adb emu kill`) before signing.

- Device B: `Signer: wait for request` → `signed request cb0d199960cc0449269581a950da50e5`.
- Device A: `Initiator: start 2-of-3 signing` →

```
signature: fe2431c8d0d3de555cd19dc5706f6c9f9b74b0c2b3dc343eba050db854095a1b
           b4f06cc84ac92a06cb37f1b2828f49d86655f4b7ceb2ca4eabb323532e11fa2b
verified under ak: true
participants: initiator 01 + 1 remote (2-of-3)
```

The signature is produced from device A's share and device B's share only;
device C's share was not needed and its device was off.


### 2.5 Real funded send (the full pipeline)

The distributed vault was funded from an external testnet wallet:

| Event | Value |
|---|---|
| Funding received | **0.125 tZEC** |
| Funding txid | `2e91810c2b971a0522c9e5c3adef9839829df3f15899403d1ece94f3a03793c0` |
| Funding height | `4 761 970` |

ZIP-315 behaviour was observed and is correct: the external note is not
spendable until **10 confirmations** (an early proposal failed with
`Insufficient balance (have 0, need 110000 including fee)`); after the note was
confirmed, the proposal succeeded.

Send (self-transfer to the same UA, to exercise the full spend path):

| Step | Result |
|---|---|
| Proposal | 1 shielded spend, fee `0.0001 ZEC`, sighash `ed2d83e6c2139b2aa69f209c705333abce29f06f2b7c10f3d67c7efa3638ef54` |
| Signing | **distributed 2-of-3**: device A (initiator) + device B (signer), device C powered off |
| Proofs + extraction | real Halo2 Orchard/Ironwood proof, `9 166`-byte v6 transaction |
| txid | `ed2d83e6c2139b2aa69f209c705333abce29f06f2b7c10f3d67c7efa3638ef54` |
| Broadcast | `lightwalletd accepted the transaction.` |
| Mined | height `4 762 442` |
| Final balance | `0.1249 ZEC` (0.125 − 0.0001 fee; the 0.001 returned to the same vault) |
| History | shows the funding `+0.125` and the spend `-0.0001` with the txid above |

This is the first end-to-end **distributed** spend: two independent devices
signed a real Orchard/Ironwood PCZT, the proof was generated, and the
transaction was accepted and mined on Zcash testnet. The third share was not
needed and its device was off.

### 2.6 Bugs found and fixed during the funded run

1. **Ironwood bundles (NU6.3+).** The testnet wallet builds Ironwood actions,
   while Route C/D only parsed the Orchard bundle. Added
   `Verifier::with_ironwood` and `Signer::sign_ironwood_with` support; spends now
   carry `pool = "orchard" | "ironwood"`.
2. **Dummy spends.** PCZTs can contain padding spends with a foreign `rk`. The
   proposal now filters spends by `rk == ak + alpha·G`, so only vault spends are
   signed.
3. **Action index.** Signatures are applied to the real bundle action index, not
   the position in the filtered list.

### 2.7 Screenshots

| File | Content |
|---|---|
| `g01_dashboard_5554.png` | Device A dashboard: distributed, 1 signer, same UA, `● 01` |
| `g01_dashboard_5556.png` | Device B dashboard: same UA/ak, `● 02` |
| `g01_dashboard_5558.png` | Device C dashboard: same UA/ak, `● 03` |
| `g02_sign_result_5554.png` | Device A: 64-byte signature, `verified under ak: true` |
| `g03_signer_5556.png` | Device B: handled request id |
| `g04_broadcast_accepted.png` | lightwalletd accepted the transaction |
| `g05_after_broadcast.png` | Dashboard after broadcast |
| `g06_history.png` | History: funding `+0.125` and spend `-0.0001`, both txids |

---

## 3. What is verified vs. blocked

| Item | Status |
|---|---|
| Networked 3-party DKG over a real relay | PASS (Rust test + 3 devices) |
| One share per device, never exchanged | PASS (per-recipient AEAD; relay sees ciphertext) |
| Identical group key / FVK / UA on all devices | PASS |
| 2-of-3 signing with the third device offline | PASS |
| Signature verifies under the group key | PASS |
| Nonce one-shot, fresh per request | PASS (existing tests + design) |
| Real Orchard/Ironwood PCZT signed by two devices | **PASS** — txid `ed2d83e6…` mined at `4 762 442` |
| Broadcast of a distributed-signed tx | **PASS** — accepted by lightwalletd |
| Participant authentication (PKI) | NOT IMPLEMENTED — room passphrase only (documented) |
| Relay TLS | NOT IMPLEMENTED — end-to-end encrypted payloads; metadata visible |

---

## 4. Reproduction

```bash
# relay
cd frost-core
cargo run --features wallet --bin zkf-relay -- 0.0.0.0:9735

# three emulators (Android 14, x86_64, KVM)
emulator -avd frost  -port 5554 -no-window -accel on &
emulator -avd frost2 -port 5556 -no-window -accel on &
emulator -avd frost3 -port 5558 -no-window -accel on &

# each device: install, launch, Distributed DKG (3 devices),
# same passphrase, participant 01/02/03, Run distributed DKG

# signing: device B "Signer: wait for request", then device A
# "Initiator: start 2-of-3 signing"; device C may be off
```

Rust-only check:

```bash
cargo test --features wallet --test distributed
```
