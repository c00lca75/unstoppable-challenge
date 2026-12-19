# ROUTE_G_AUDIT — Distributed FROST 2-of-3

**Date:** 2026-12-19
**Goal:** three independent participants (devices A/B/C) each hold one secret
share, run a networked DKG, and any two can sign an Orchard transaction while
the third is offline. No server or peer ever receives another participant's
secret share.

---

## 1. What existed before Route G

| Layer | State |
|---|---|
| Route C/D | real Orchard PCZT, FROST 2-of-3, per-share verification, aggregation, Halo2 proofs, official extraction, ZIP-244 txid |
| Route E | Android APK, UniFFI (JNA), Rust crypto on device |
| Route F | 11-screen testnet wallet, lightwalletd sync, Keystore-sealed shares, Argon2id backups, PCZT send pipeline |

The DKG in `src/ceremony.rs` is **in-process**: it calls `frost_core::keys::dkg`
part1/part2/part3 for all three participants in one loop and returns all three
`KeyPackage`s. That is a correct DKG, but it is not distributed: one process
sees every share. Route G had to replace exactly this.

---

## 2. Findings that drive the design

### 2.1 DKG round-2 carries plaintext secret shares

`frost-core 3.0.0`, `keys/dkg.rs`:

```rust
pub struct Package<C> {
    header: Header<C>,
    pub(crate) signing_share: SigningShare<C>,   // <-- plaintext secret share
}
```

The doc comment says the package "must be sent on a confidential and
authenticated channel". `frost-core` does **not** encrypt it.

**Consequence:** a relay that forwards round-2 messages would see every secret
share. Route G must add per-recipient encryption; this is the central security
requirement.

### 2.2 Round-1 packages are public

`round1::Package` contains the commitment vector and a proof of knowledge. It is
safe to publish; it is also what binds each participant's identity for the DKG.

### 2.3 Signing messages are public by design

Signing commitments (`round1::SigningCommitments`) and signature shares
(`round2::SignatureShare`) reveal nothing about the long-term share when nonces
are one-shot. They can traverse an untrusted relay.

### 2.4 Nonce lifecycle

`Signer` keeps nonces in memory and consumes them exactly once
(`SignerState::Committed(Option<..>)` → `take()` → `Signed`). `nonces.rs` adds a
crash-safe file store for single-process use. For Route G:

- every signing request creates **fresh** `Signer` objects (fresh nonces);
- a request has a unique id and a fixed `(message, alpha)` pair;
- sessions are never persisted, so a restart discards nonces (safe);
- a participant never signs a different message with the same nonces.

### 2.5 FFI surface

`Session::build_package`/`aggregate` keyed participants by list position
(`1..n`). Route F added `build_package_with_ids`/`aggregate_with_ids`; Route G
reuses them so participants `01+03` work as well as `01+02`.

### 2.6 Android storage and backups

Shares are sealed at rest with a Keystore-wrapped random secret; backups use
Argon2id + XChaCha20-Poly1305. Route G stores one share per device, exactly like
Route F; nothing changes in the storage model.

---

## 3. Threat model

| Adversary | Capability | Mitigation |
|---|---|---|
| Relay operator | sees and can reorder/drop all traffic; can inject messages | never sees the passphrase, the room key, or plaintext round-2 shares; key substitution is prevented by sealing X25519 keys under the room key; dropped messages only cause a timeout |
| Network observer | passive | traffic contains ciphertext for shares; signing messages are public |
| Malicious participant | knows the room passphrase; can forge relay messages | **out of scope for full prevention** (no PKI); FROST verification rejects invalid commitments/shares; a malicious participant can DoS, not steal |
| Stolen device | has one share | threshold 2-of-3; one share alone cannot sign |
| Lost device | one share gone | any two remaining participants can sign; recovery from encrypted backups |

Residual risk: participants authenticate each other only by knowledge of the
room passphrase. A production deployment needs per-participant identity keys and
out-of-band fingerprint verification (documented in `ROUTE_G_SECURITY.md`).

---

## 4. Design

### 4.1 Room

- `room_id = Argon2id(passphrase, "zkf-route-g-v1")[0..16]` — public, shown in
  the UI for verification. The relay learns only this.
- `room_key = Argon2id(passphrase, "zkf-route-g-v1")[16..48]` — never sent.

### 4.2 Relay

A new `zkf-relay` binary: newline-delimited JSON over TCP, one append-only log
per room, fan-out to connected participants, `from` attributed by the server.
It is not a consensus component and holds no funds or keys.

### 4.3 DKG

1. Each participant generates `dkg::part1` and an ephemeral X25519 keypair.
2. Publishes the X25519 public key **sealed under the room key** (AEAD, AAD =
   room + participant) and the public part-1 package.
3. On all three part-1 packages: `dkg::part2` → one round-2 package per peer.
   Each is encrypted with ECDH(ephemeral, peer) + HKDF-SHA256 +
   XChaCha20-Poly1305 (AAD = room + from + to).
4. On the two incoming round-2 packages: `dkg::part3` → local `KeyPackage` +
   `PublicPackage`.
5. `ak` is the group key; `(nk, rivk)` are derived deterministically from
   `ak` + room id, so every device gets the same FVK/UA without coordination.

### 4.4 Signing

- The initiator publishes `sreq {id, sighash, alpha}` and its own commitment.
- A second participant publishes its commitment for that id.
- The initiator builds the package with explicit ids, publishes `spkg`.
- Both publish signature shares; the initiator aggregates, verifies under
  `rk = ak + alpha·G`, and uses the signature (PCZT or test digest).
- The third participant is not contacted.

### 4.5 Transport shape

All network work is inside blocking UniFFI calls (`dkg_run`,
`distributed_sign_start`, `distributed_sign_participate`) with explicit
timeouts. Kotlin runs them on its worker thread; the UI shows "waiting for
participants". This keeps the protocol state machine in Rust, where the secrets
are.

---

## 5. Compatibility

- No change to Route C/D transactions, PCZT handling, Halo2 or extraction.
- No change to Route E/F screens except additive ones.
- The wallet layer is reused unchanged: the distributed vault is imported as a
  view-only UFVK account and synced by every participant.
- `cargo test` (29) and `cargo test --features wallet` remain green; Route G
  adds its own integration test.

---

## 6. Open questions / decisions taken for the prototype

1. **Relay trust:** untrusted log + room-key sealing; no PKI. Documented.
2. **Networked DKG timeout:** 180 s; a missed participant aborts the ceremony
   (no partial key material is usable).
3. **Test signing without funds:** a SHA-256 test digest with `alpha = 0` proves
   the distributed threshold signature; the real PCZT path is wired but needs
   testnet funds.
4. **Third participant offline:** explicitly tested.
5. **Passphrase reuse:** each ceremony should use a fresh passphrase; the relay
   keeps the room log in memory only.
