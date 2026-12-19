# ROUTE_G_IMPLEMENTATION — True Distributed FROST 2-of-3

**Date:** 2026-12-19
**Baseline:** Routes C/D/E/F (unchanged cryptography, wallet and Android app).
**Goal:** three independent devices, one secret share each, networked DKG, and
2-of-3 threshold signing with the third participant offline.

---

## 1. Architecture

```
 Device A (01)                relay (untrusted)               Device B (02)
 ┌─────────────┐   TCP/JSON   ┌──────────────┐   TCP/JSON   ┌─────────────┐
 │ DKG part1   │─────────────▶│ append-only  │◀─────────────│ DKG part1   │
 │ X25519 pk   │              │ log per room │              │ X25519 pk   │
 │ part2 → B,C │  ciphertext  │              │  ciphertext  │ part2 → A,C │
 │ part3       │─────────────▶│  no keys,    │◀─────────────│ part3       │
 └─────────────┘              │  no shares   │              └─────────────┘
                              └──────────────┘
                                     ▲
                                     │ (only during DKG / when signing)
                              Device C (03) — may be offline for signing
```

The relay is a **dumb, untrusted message log**. It knows a public room id, never
the passphrase, never a room key, never a plaintext share, and it signs nothing.

### 1.1 New Rust modules

| File | Contents |
|---|---|
| `frost-core/src/distributed.rs` | room derivation, relay client, per-recipient transport crypto, `dkg_run`, `distributed_sign_start`, `distributed_sign_participate`, deterministic vault view |
| `frost-core/src/relay.rs` | TCP relay server (one log per room, fan-out, `from` attribution) |
| `frost-core/src/bin/zkf-relay.rs` | relay binary (`zkf-relay [host:port]`, default `0.0.0.0:9735`) |
| `frost-core/tests/distributed.rs` | 3-participant DKG + 2-of-3 signing over real TCP |

### 1.2 New FFI (UniFFI)

| Function | Purpose |
|---|---|
| `dkgRun(participant, passphrase, relayUrl, timeoutSecs)` → `Share` | full 3-party DKG over the relay; returns only the local share |
| `distributedRoomId(passphrase)` | public room id for verification |
| `distributedVaultView(share, roomId)` | deterministic FVK/address shared by all participants |
| `distributedSignStart(participant, pass, relay, message, alpha, share, timeout)` | initiator role; returns verified aggregated signature (hex) |
| `distributedSignParticipate(participant, pass, relay, share, timeout)` | signer role; returns the handled request id |
| `testDigest(text)` | SHA-256 for the funding-independent signing test |
| `fvkToUnifiedAddress(fvk)` | Orchard-only UA from the shared FVK |

### 1.3 Android

- Welcome → **Distributed DKG (3 devices)**.
- New screen: relay URL, room passphrase, participant selector, DKG button.
- New screen: distributed signing test — `Initiator` and `Signer` roles.
- `VaultAccount` carries `distributed` and `room`; the dashboard shows
  `TESTNET · DISTRIBUTED` and the local signer count.
- The Send review screen offers **Sign distributed (2-of-3)** for a distributed
  vault, asking for the room passphrase (never stored).

---

## 2. Protocol

### 2.1 Room

- `room_id = Argon2id(passphrase, "zkf-route-g-v1")[0..16]` (public).
- `room_key = Argon2id(passphrase, "zkf-route-g-v1")[16..48]` (secret).
- Argon2id parameters: m = 19 MiB, t = 2, p = 1.

### 2.2 DKG

1. `dkg::part1(id, 3, 2)` → public round-1 package.
2. Ephemeral X25519 keypair; public key sealed under `room_key`
   (XChaCha20-Poly1305, AAD = room + participant), published as `key`.
3. Round-1 package published as `p1`.
4. Wait for all three `key` + `p1` messages (backlog + live).
5. `dkg::part2` → one round-2 package per peer. Each is serialized, encrypted
   with ECDH + HKDF-SHA256 + XChaCha20-Poly1305 (AAD = room + from + to) and
   published as `p2` addressed to that recipient.
6. Wait for the two `p2` addressed to this participant, decrypt, `dkg::part3`
   → local `KeyPackage` + `PublicKeyPackage`.
7. `ak = group key`; `(nk, rivk)` derived deterministically from `ak` and the
   room id, so every device derives the same FVK/UA with no exchange.

### 2.3 Signing (2-of-3)

1. Initiator publishes `sreq {id, message, alpha}` and its own `scommit`.
2. One other participant publishes `scommit` for the same id.
3. Initiator builds the package with **explicit participant ids**
   (`build_package_with_ids`), publishes `spkg`.
4. Both publish `sshare`; initiator aggregates with explicit ids, checks
   `verifyFinal(rk)`, and returns the signature.
5. The third participant is never contacted. If it is offline, nothing changes.

### 2.4 PCZT integration

For a real send, `message` is the PCZT shielded sighash and `alpha` is the
per-spend PCZT randomizer. The initiator applies the returned signature to its
local PCZT (`applySpendSignature`), then proves and extracts as in Route D/F.
The signer never needs the PCZT, only the sighash and alpha.

---

## 3. Running a ceremony

```bash
# relay on the host (reachable from emulators as 10.0.2.2:9735)
cd frost-core
cargo run --features wallet --bin zkf-relay -- 0.0.0.0:9735

# three devices / emulators: same passphrase, different participant slot,
# press "Run distributed DKG" within the timeout (180 s)
```

Signing test (funding-independent): on the signer device press
**Signer: wait for request**, then on the initiator press
**Initiator: start 2-of-3 signing**. The initiator prints the 64-byte signature
and `verified under ak: true`. The third device can be powered off.

---

## 4. What is real vs blocked

**Real**

- Networked 3-party DKG over TCP; each process only ever holds its own share.
- Per-recipient encryption of round-2 secret shares; the relay sees ciphertext.
- Deterministic FVK/UA identical on all participants.
- 2-of-3 threshold signing with the third participant offline.
- Real integration test (`tests/distributed.rs`) over real TCP.

**Verified with real testnet funds**

- Distributed signing of a real Orchard/Ironwood PCZT: two devices produced the
  signature, Halo2 proved it, the transaction was extracted (9 166 bytes),
  accepted by lightwalletd and mined (txid `ed2d83e6…`, height `4 762 442`).
- The pipeline supports both Orchard and Ironwood bundles and filters padding
  spends by `rk == ak + alpha·G`.

**Out of scope (documented)**

- PKI / per-participant identity keys (room passphrase is the only
  authentication).
- TLS on the relay (run it on localhost/LAN; messages carrying secrets are
  already end-to-end encrypted).
- Persistent relay storage (in-memory; a restart clears rooms).
- Mainnet (testnet only).

---

## 7. UX pass (after the funded demo)

The wallet was brought closer to the original Unstoppable design and the main
UX gaps found in review were fixed:

- **Design system:** Manrope, `#151515`/`#232323`, yellow `#FFB700`, green
  `#0AC18E`, 16 dp cards, pill buttons, Unstoppable vector icons, bottom
  navigation (Wallet / History / Send / Settings) with a selected state.
- **State:** last balance/tip is cached; on launch the dashboard shows it
  immediately with "updated N min ago" and syncs automatically.
- **Pull-to-refresh** on Wallet and History; refresh icon in the top bar.
- **Honest balance:** "Available X · Y confirming" and a dedicated dialog when
  received notes still need 10 confirmations (instead of "insufficient funds").
- **History:** direction icons, `Received/Sent`, amount, block, short txid;
  tap opens a detail screen (status, block, fee, full txid, copy); pending
  broadcasts appear immediately and disappear once mined.
- **Send:** live address validation, paste, "use maximum", review with
  recipient/amount/fee/total, collapsible technical details, explicit
  broadcast confirmation, success screen with the pending txid.
- **Signing:** room id display/copy, 60 s signer window with a clear message,
  participant labels (this device / remote), "third participant not needed".
- **Security UX:** passphrase strength meter, repeat field, backup verified by
  an in-memory decrypt before saving, clipboard auto-clears after 60 s, danger
  button for delete, diagnostics moved out of the main UI.
- **Onboarding:** "How it works" card and dialog; a11y content descriptions and
  11 sp nav labels.

Known remaining gaps: no QR scanner in Send (camera), no fiat value, dark theme
only, and signing requests still require the signer to be waiting (no push
inbox).
