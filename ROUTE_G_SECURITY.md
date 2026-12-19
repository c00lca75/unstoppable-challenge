# ROUTE_G_SECURITY — Distributed FROST 2-of-3

**Date:** 2026-12-19
**Scope:** networked DKG, threshold signing, the untrusted relay, transport
encryption of secret shares, nonce lifecycle, and the Android integration.

---

## 1. Assets

| Asset | Holder | Compromise impact |
|---|---|---|
| FROST share `s_i` | exactly one device | with one more share: theft of vault funds |
| DKG round-2 packages | sender → recipient only | leak of all shares (catastrophic) |
| Room passphrase | participants' memory | ability to join the room and decrypt sealed keys |
| Room key | participants only | decrypts sealed X25519 keys; relay never has it |
| FROST nonces | Rust `Signer`, memory only | reuse leaks `s_i` |
| Orchard UFVK | each device's wallet DB | viewing only |

---

## 2. Why transport encryption is mandatory

`frost-core` 3.0.0 `dkg::part2` returns:

```rust
round2::Package { header, signing_share }   // plaintext secret share
```

The library documents that this package must travel over a *confidential,
authenticated* channel but does not provide one. A relay that forwards it
verbatim would learn every share.

Route G therefore encrypts each round-2 package **per recipient**:

1. Every participant generates an ephemeral X25519 keypair.
2. The public key is published sealed under the room key
   (XChaCha20-Poly1305, AAD = room id + participant id). The relay cannot
   substitute it without the room key (MITM prevention against the relay).
3. For each peer: `shared = X25519(sk_i, pk_j)`;
   `key = HKDF-SHA256(shared, salt = room_id, info = "zkf-route-g-p2" || i || j)`;
   the serialized package is encrypted with XChaCha20-Poly1305
   (AAD = room + i + j) and a fresh 24-byte nonce.
4. Only the addressed recipient can decrypt; the relay sees ciphertext.

Round-1 packages (commitments + proof of knowledge) are public; signing
commitments and signature shares are public by design.

---

## 3. Room derivation

```
Argon2id(passphrase, salt = "zkf-route-g-v1", m = 19 MiB, t = 2, p = 1) -> 48 B
room_id  = out[0..16]   (sent to the relay, shown in the UI)
room_key = out[16..48]  (never sent)
```

Consequences:

- the relay cannot guess the passphrase (Argon2id) or decrypt anything;
- participants verify they are in the same room by comparing the displayed
  room id (or the resulting address) out of band;
- a fresh passphrase per ceremony is recommended (the relay log is in-memory
  but replays on reconnect).

---

## 4. Threat model and residual risks

| Adversary | Result |
|---|---|
| Relay operator (honest-but-curious) | sees room id, public DKG packages, commitments/shares; **no secret shares** |
| Relay operator (malicious, MITM) | cannot forge sealed X25519 keys without the room key; cannot decrypt `p2`; can drop/reorder → DoS/timeout only |
| Passive network observer | sees ciphertext for shares; public signing traffic |
| Malicious participant 3 | knows the room key; **can** decrypt other participants' sealed keys and impersonate them to the relay. This is not prevented (no PKI). FROST verification rejects invalid commitments/shares; the impact is DoS, not key theft |
| Stolen device | one share; 2-of-3 threshold prevents signing; backup passphrase protects the exported share |
| Lost device | any two remaining shares can sign; no recovery protocol beyond encrypted backups |

**Residual risk (documented):** participant authentication rests on the shared
room passphrase. A production system needs per-participant identity keys,
signed transcripts, and out-of-band fingerprint verification.

**Residual risk:** the relay runs without TLS in this prototype. Secrets are
already end-to-end encrypted, but metadata (who talks to whom, message sizes)
is visible. Put the relay behind TLS or a private network for real use.

---

## 5. Nonce lifecycle

- `Signer` creates fresh nonces in Rust and consumes them exactly once.
- Each signing request has a unique 16-byte id and a fixed `(message, alpha)`.
- A signer creates a **new** `Signer` per request; a `Signer` is never reused
  across requests or spends.
- Nonces are never persisted; a restart discards them. A restarted signer may
  re-commit with fresh nonces (the coordinator may then time out) — it can never
  reuse an old nonce.
- The initiator verifies every aggregated signature under `rk` before returning
  it; invalid shares are rejected by `verifyShare`/PCZT signer.

---

## 6. Key handling on the device

Unchanged from Route F:

- the share is an opaque Rust object;
- at rest it is Argon2id + XChaCha20-Poly1305 encrypted, and the wrapping secret
  is sealed by Android Keystore AES-256-GCM;
- the room passphrase is **not stored**; the signing UI asks for it per session;
- no share, nonce or passphrase is logged.

---

## 7. Self-audit checklist

| Check | Result |
|---|---|
| Relay never receives plaintext round-2 shares | PASS (per-recipient AEAD) |
| Relay cannot decrypt sealed X25519 keys | PASS (room key never sent) |
| Relay cannot substitute peer keys | PASS (AEAD with room key + participant AAD) |
| Different participants derive the same vault | PASS (deterministic `nk/rivk`) |
| Signing works with the third participant offline | PASS (integration test + device demo) |
| Nonces one-shot and never reused | PASS (existing tests + per-request `Signer`) |
| Final signature verified before use | PASS |
| No secret logging | PASS (code review) |
| Mainnet impossible | PASS (testnet constant) |
| Participant impersonation prevented | **NO** — needs PKI (documented) |
| Relay transport confidentiality | **NO** — needs TLS (documented) |

---

## 8. Known gaps / next steps

1. Per-participant identity keys + signed transcript + fingerprints.
2. TLS or Noise for the relay connection.
3. Persistent, authenticated relay storage with room expiry.
4. Distributed signing of real PCZT spends (blocked only by testnet funds).
5. Rate limiting and room access control on the relay.
