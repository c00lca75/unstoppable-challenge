# Frost Wallet — Security Architecture

**Snapshot:** 2026-12-19 **22:15** (+05). The review-first flow, encrypted requests, roster
bootstrap/adoption and legacy-seal retirement are now **wired in source**. The checked-in
bindings/.so/APK are stale (20:19/20:24/20:25) and no build/tests were run, so the demo APK
cannot exercise the new FFI. Status labels: **wired (source)** vs **primitive** vs **absent**.
See `INDEPENDENT-REVIEW-2026-12-19.md` (final delta) and `SECURITY_FIXES.md`.

---

## 1. Components

| Component | File(s) | Runs where | Holds secrets |
|---|---|---|---|
| FROST core + DKG + signing | `frost-core/src/{ceremony,distributed,sign,split_sign,nonces,curve}.rs` | device (Rust, via UniFFI/JNA) | shares, nonces (memory) |
| Authenticated DKG / identity / roster | `frost-core/src/{identity,roster,roster_hello,distributed}.rs` | device (wired: bootstrap/adopt/signing) | identity seed (plaintext 0600), roster |
| Transaction intent / review | `frost-core/src/intent.rs`, `uniffi_api.rs` (`inspect_pczt_for_signer`) | device (wired: hard gate + signer review) | PCZT (memory) |
| Request/session guard | `frost-core/src/request_guard.rs` | device (wired: peek/commit) | stored PCZT (plaintext until commit/reject/24 h) |
| PCZT parse / prove / extract | `frost-core/src/{pczt,route_d}.rs` | device | PCZT (contains FVK/witnesses) |
| Wallet layer (lightwalletd, DB, proposal, backups) | `frost-core/src/wallet_api.rs` | device | view-only UFVK; share blobs transiting |
| UniFFI surface | `frost-core/src/uniffi_api.rs` | boundary | opaque `Share`/`Signer` |
| Relay server | `frost-core/src/relay.rs`, `bin/zkf-relay.rs` | untrusted host | **none** (no passphrase, no room key, no plaintext share); forwards signed envelopes |
| Android app | `android/app/src/main/java/io/frostun/wallet/*.kt` | device | share blobs, wrap secret (auth-bound on API 30+; legacy retired after proven unlock), identity seed, stored PCZT; shares decrypted only after device auth |
| `lightwalletd` | external | remote | none (sees IP + scanned ranges) |
| Zcash chain | external | — | — |

There is **no** server-side wallet, no account service, no telemetry, and no database of
users. The only stateful network element is the relay's in-memory message log.

---

## 2. Trust boundaries

```
┌──────────────────────────── device A ────────────────────────────┐
│ Kotlin UI ── UniFFI/JNA ── Rust core                              │
│   │                          ├── Share s_A (opaque, memory)       │
│   │                          ├── Signer nonces (memory only)      │
│   │                          ├── wallet.db (view-only, plaintext) │
│   │                          ├── identity seed (plaintext 0600)   │
│   │                          ├── stored PCZT (plaintext JSON)     │
│   │                          └── share blob (Argon2id+XChaCha20)  │
│   └── wrap secret (Keystore AES-GCM; auth-bound on API 30+,       │
│                     legacy non-auth copy retained)                │
└───────────────┬──────────────────────────────────────────────────┘
                │ TCP/JSON, plaintext transport
                │ payloads: p2 = ECDH+HKDF+XChaCha20; keys = room-key AEAD
                │ envelopes: Ed25519 identity/sig (new, primitive)
┌───────────────▼──────────────────────────────────────────────────┐
│ relay: room log, fan-out, `from` attributed by connection        │
│ sees: room id, participant ids, p1, commitments, shares, sizes   │
│ cannot: open p2, open sealed keys, sign                          │
└───────────────┬──────────────────────────────────────────────────┘
                │ same transport
┌───────────────▼──────────────────────────────────────────────────┐
│ device B (same shape as A)                                        │
└───────────────┬──────────────────────────────────────────────────┘
                │ gRPC over TLS (rustls + webpki roots)
┌───────────────▼──────────────────────────────────────────────────┐
│ lightwalletd → Zcash testnet                                     │
└──────────────────────────────────────────────────────────────────┘
```

**Boundary rules**

1. A secret share exists in plaintext only inside the Rust process that generated it, and
   inside an encrypted blob at rest. It is never an FFI string (`uniffi_api.rs:84-135`).
2. `p2` crosses the relay only as per-recipient ciphertext. Public by design: `p1`,
   commitments, signature shares, group key (and the new signed envelopes).
3. The relay's `from`/`seq` are not trusted: the new envelope signature covers `room/kind/id/
   to/from/payload` (`identity.rs:315-342`), so a relay cannot re-attribute a message; `seq` is
   ordering metadata and is covered by the `RequestStore` replay guard, not by the signature.
4. `lightwalletd` is untrusted for the view, trusted only for delivering blocks that the
   client validates.

---

## 3. Key hierarchy

```
user passphrase ──Argon2id(fixed salt, m=19456,t=2,p=1, 48 B)──┬─> room_id  (public, 16 B)
                                                               └─> room_key (secret, 32 B)
                                                                     │
                                        seals each participant's ephemeral X25519 public key
                                                                     │
DKG (frost-core dkg part1..3) ──> share s_i (secret, per device)
                              └─> group key ak (public)
                                     │
PCZT spend alpha ──────────────> rk = ak + alpha·G  (public, in the PCZT)
                                     │
FROST 2-of-3 over sighash ─────> RedPallas spend-auth signature (64 B)

backup passphrase ──Argon2id(random 16 B salt)──> key ──XChaCha20-Poly1305──> share blob
wrap secret (32 B random) ──Keystore AES-256-GCM──> sealed in prefs
  - API 30+: auth-bound key `zkf_local_wrap_auth_v1` (`setUserAuthenticationRequired`)
  - legacy: non-auth key `zkf_local_wrap_v1` (retained after migration = bypass)
share blob at rest = Argon2id+XChaCha20-Poly1305(share, key = wrap secret)

device identity (Ed25519 seed, plaintext 0600) ──> signed envelopes/invites/roster
  - not the FROST share; losing it cannot move funds, but it can impersonate the device
```

Two independent viewing-material paths:

| Path | Where | How `nk`,`rivk` are chosen | Consequence |
|---|---|---|---|
| Local "create vault" | `MainActivity.kt:651-694` → `choose_viewing_material` (`uniffi_api.rs:188-202`) | random valid pair | UFVK is not derivable from public values |
| Distributed DKG | `distributed_vault_view` (`distributed.rs:484-496`) → `deterministic_viewing_material` (`vault.rs:49-71`) | SHA-256(`ak` ‖ `room_id` ‖ counter ‖ label) | anyone with `ak` + room id can rebuild the UFVK (see THREAT-MODEL S15) |

The FVK is always `ak‖nk‖rivk` (96 bytes, `vault.rs:29-43`). `ak` is the first 32 bytes; the
app displays it in Settings (`MainActivity.kt:1790`).

---

## 4. DKG flow (distributed)

1. `room_material` derives room id/key (`distributed.rs:41-54`).
2. `dkg::part1(id, n, t)` → public round-1 package; ephemeral X25519 keypair
   (`distributed.rs:349-352`).
3. Publish `key` = X25519 pk sealed under room key, AAD `room:participant:key`
   (`distributed.rs:201-217`) and `p1` (`distributed.rs:361-370`).
4. Wait until `n` distinct `from` ids have a key and a `p1` (`distributed.rs:380-403`).
   **No identity binding, no duplicate detection, no roster check.**
5. `dkg::part2` → one package per peer; each sealed with
   `X25519(sk_i, pk_j)` → HKDF-SHA256(salt=room, info="zkf-route-g-p2"‖i‖j) →
   XChaCha20-Poly1305, AAD `room:from:to:p2` (`distributed.rs:405-432, 246-313`).
6. Wait for `n-1` `p2` addressed to this participant (`distributed.rs:434-454`), decrypt,
   `dkg::part3` → `KeyPackage` + `PublicKeyPackage` (`distributed.rs:466-469`).
7. `ak` = group key; the vault view is derived locally (`distributed.rs:484-496`).

Trust properties (legacy): the relay cannot read `p2` or substitute a peer key without the room
key; it can inject public `p1` (DoS) and relabel `from` (DoS). A passphrase holder can fill slots
(THREAT-MODEL S2).

### 4.1 Authenticated DKG (wired in source)

**Distributed** vaults use `dkg_run_authenticated_bootstrap` (`distributed.rs:2209-2324`); the
local Create flow still uses in-process `runDkg` (one saved share, receive-only). In the
distributed flow, devices exchange
signed `RosterHello`s (`roster_hello.rs`), bind each slot to one Ed25519 identity, reject
duplicate slots/identities, then run `dkg_run_authenticated` (`869-1160`) with signed
`key`/`p1`/`p2`, ceremony id/roster hash checks, the ceremony id inside the `p2` AEAD, a
transcript hash and a saved roster with verifying shares. The app calls it via
`dkgRunAuthenticatedBootstrap` (`MainActivity.kt:2871`).

Existing vaults use `roster_adopt` (`2345-2548`): signed hellos carry the group key and the
verifying share; a quorum of `threshold` devices is required; existing bindings are never
rebound; missing slots can be added; the UI shows fingerprints and requires confirmation
(`showRoster`, `MainActivity.kt:2200`).

The relay forwards the `identity`/`sig` fields and rejects a second live connection for the
same slot (`relay.rs:104-118, 156-181`). This binds slots to identities but **does not** prove
"one person, one device"; slot allocation is trust-on-first-use/social, and the bootstrap
auto-confirms the roster hash (`MainActivity.kt:2913-2919`). See THREAT-MODEL S2/S24.

---

## 5. Signing flow

### 5.1 Local (all shares on one device)

`signProposal` (`MainActivity.kt:1591-1670`):

1. `authorizeSecrets` (device auth + unwrap) is required first.
2. `inspectedProposalOrRefuse` (`MainActivity.kt:1654-1678`) must pass: parsed PCZT, `ReviewPolicy`,
   matching sighash. It returns null and shows the reason on any failure; signing stops.
3. `Session(sighash, alpha, share[0])`; one `Signer` per share; `commit()`.
4. `buildPackageWithIds`; `signWithAlpha` (or the checked call if the binding exists);
   `verifyShare` per share.
5. `aggregateWithIds`; `verifyFinal(sig, rk)`; `applySpendSignature` per spend.
6. `proveAndExtract`; a separate broadcast confirmation.

This path signs a PCZT the app itself built from the user's input, so the self-review has
meaning — but the "hard refusal" is not enforced when inspection fails (`TRANSACTION-REVIEW.md`).

### 5.2 Distributed — legacy (diagnostics only)

`distributed_sign_start` (`distributed.rs:573-682`):

1. Random 16-byte request id; `Session(message, alpha)`; local `Signer.commit()`.
2. Publish `sreq {message, alpha, initiator}` and `scommit`.
3. Collect `scommit` until `threshold`.
4. `build_package_with_ids` → publish `spkg`; sign locally; publish `sshare`.
5. Collect `sshare`; `aggregate_with_ids`; `verify_final`.

`distributed_sign_participate` (`distributed.rs:689-741`): waits for `sreq`, parses
`{message, alpha}`, commits, waits for `spkg`, signs **whatever package arrives**. `parse_req`
now requires a `pczt` **field** but never parses it, so a dummy field still yields a blind
signature. The app's main send does **not** use this; it uses `distributedSignStartPczt`. The legacy
initiator is diagnostics-only and incompatible with the new signer.

### 5.3 Distributed — review-first (wired in source)

- Initiator `distributed_sign_start_pczt` (`1885`): hard review gate, roster/identity checks,
  inspect the PCZT, build the intent/sighash/alpha/session, send a signed `sreq` whose payload
  is **encrypted under the room key** (`1322-1348`), collect signed commitments, publish `spkg`,
  sign with `sign_with_alpha_checked`, collect shares, aggregate, verify.
- Signer `distributed_sign_peek` (`1540`): verify envelope/roster/initiator, decrypt and parse
  the request, check roster/vault/threshold, re-inspect the PCZT, check
  sighash/intent/alpha/session, persist the request; `sweep` old payloads first.
- Signer `distributed_sign_commit` (`1672`): load the record, check the approved intent,
  re-inspect the stored PCZT, check the package message **before** consuming nonces, verify the
  commitment slots, sign, erase the PCZT + burn the request/session, send the share.
- `distributed_sign_reject` (`1839`): explicit refusal; erases the PCZT, keeps the burn marker.
- Android: review screen, single-use 5-minute `SigningApprovals`, reject dialog
  (`MainActivity.kt:3157, 3223, 3352, 3430`).

**Artifact caveat:** the checked-in bindings/.so/APK predate this; the current APK fails closed.
**Residual:** reject reasons/sizes/timing are visible to the relay; the stored PCZT is plaintext
until commit/reject/24 h; change/padding classification is unverified.

### 5.4 Nonce lifecycle

- Nonces are created in Rust (`round1::commit`) and kept in `SignerState::Committed(Option<..>)`.
- `sign_with_alpha` takes the nonces (`Option::take`), sets state `Signed`, then deserializes
  the package/alpha. A failure after `take` consumes the nonces (fail-closed).
- A second `sign_with_alpha` returns `nonces already used` (tested).
- A `Signer` is created per request and never reused.
- `nonces.rs` is a crash-safe file store used only by Rust tests; the app relies on memory-only
  nonces. The new `RequestStore` is a request/session guard, not a nonce store.
- **Invariant to preserve:** one nonce pair must never sign two different messages. The new
  `commit` checks the package message before consuming the nonce (`distributed.rs:1492-1530`);
  the legacy path does not.

---

## 6. What is local vs coordinator vs protocol

| Thing | Local to a device | Visible to coordinator | Part of the protocol |
|---|---|---|---|
| Share `s_i` | yes | never | threshold input |
| Nonces | yes | never | commitments only |
| PCZT bytes | initiator builds; **new flow sends the full PCZT to the signer**; legacy sends only sighash/alpha | yes (initiator) / signer (new) | new request payload; not in the legacy one |
| Sighash, `alpha` | initiator computes; signer receives | yes | signed message + randomizer |
| Commitments, signature shares | — | yes | public |
| Intent (recipient/amount/memo/fee) | derived from the PCZT in the new flow | **not sent** as a summary; the signer re-derives it | bound by the intent hash (new) |
| Roster / identity | local identity + roster (new) | relay sees signed envelopes | signed envelope (new) |
| Room id | yes | relay sees | public |
| Room key | yes | never | transport sealing |
| Public peer keys | yes | relay sees sealed | ECDH |
| UFVK | every device | — | view only |
| Wallet DB | every device | — | local cache |

The coordinator is **not trusted** with secrets. In the new flow it is also not trusted with the
*meaning* of the message: the signer re-inspects the PCZT and refuses a mismatch. In the legacy
flow it is still trusted with the meaning — the signer has no way to check it.

---

## 7. Data at rest

| File / store | Path | Protection | Notes |
|---|---|---|---|
| Account JSON | `files/wallet/account.json` | app sandbox only | FVK, UA, server, room id, roles — viewing data in plaintext |
| Share blobs | `files/wallet/shares/<id>.bin` | Argon2id + XChaCha20-Poly1305 (key = wrap secret) | `Store.kt:187-200`; non-atomic `writeText` |
| Wrap secret (auth) | SharedPreferences `zkf_wallet/wrap2` | AES-256-GCM under an **auth-bound** Keystore key (API 30+) | `Store.kt:210-236`; `AuthSealer.kt` |
| Wrap secret (legacy) | SharedPreferences `zkf_wallet/wrap` | AES-256-GCM under a **non-auth** Keystore key; **retired** after a proven protected unlock | `Store.kt:228-239`; `MainActivity.kt:4000-4027`; before retirement = bypass |
| Device identity | `files/wallet/device_identity.json` | 0600 file, **plaintext hex** | `identity.rs:180-249`; not Keystore-wrapped |
| Stored PCZT | `files/wallet/rooms/<room>/requests/<id>.json` | **plaintext JSON**, erased on commit/reject, swept after 24 h | `request_guard.rs:153-315`; contains FVK/witnesses until then |
| Roster | `files/wallet/rooms/<room>/roster.json` | plaintext, atomic | `roster.rs:400-430` |
| Audit log | `files/wallet/audit.log` | plaintext hash chain | local tamper-evident only |
| Wallet DB | `files/wallet/wallet.db` (+ `-wal`, `-shm`) | **none** | notes, history, memos |
| Pending tx / invoice / signing log | SharedPreferences | none | public metadata; invoices include amounts/memos |
| Exported backup | user file (SAF) | Argon2id + XChaCha20-Poly1305 | includes public account JSON |

`forgetAll` deletes the account, shares, DB, both seals, audit log, and the auth key
(`Store.kt:330-351`), but **not** `invoices`, `relay`, `fiat_currency`, or the rate cache —
invoice memos/amounts survive "Delete wallet from this device".

---

## 8. Data in transit

| Link | Transport | Confidentiality | Integrity | Authentication |
|---|---|---|---|---|
| App ↔ relay | raw TCP, newline JSON | only payloads (`p2`, sealed keys); metadata clear | TCP checksum; app-level AEAD for `p2`; Ed25519 envelopes (new primitive) | **none** at transport level; envelope identity is checked against the roster by clients (new) |
| App ↔ lightwalletd | gRPC over TLS (rustls + webpki roots) | yes | TLS | server cert (webpki), no pinning |
| App ↔ CoinGecko | HTTPS | yes | TLS | none (public API); leaks IP, documented in UI |

The relay has no TLS, no auth, no rate limit, no expiry, and no persistence. Its log is
in-memory and lost on restart; a restart also resets `seq`. The signing request payload is
**encrypted under the room key** (`SignRequest::encrypted_payload`, `distributed.rs:1322-1348`);
the relay sees the wrapper (`initiator`, `session_id`, ciphertext), sizes/timing and plaintext
`sreject` reasons, not the transaction (THREAT-MODEL S26). The `identity`/`sig` fields are
forwarded only if both are present and well-formed (`relay.rs:156-181`); clients verify them
against the roster. The duplicate-slot check (`relay.rs:104-118`) is liveness, not auth.

---

## 9. Failure and state

| Event | Behaviour |
|---|---|
| App restart | account loads; shares are **not** decrypted until a device auth; DB persists; nonces gone |
| Crash during signing | session/nonces gone; no resumable state; re-propose |
| Relay restart | rooms gone; in-flight ceremony fails; retry |
| Participant offline | signing fails after timeout (180 s); no partial signature |
| Malformed relay message | ignored or error; no panic in the paths read |
| Keystore invalidated | `KeystorePolicy` reports it; shares are not deleted; legacy copy may be offered, else restore backup |
| Corrupt backup | AEAD failure, no partial import |
| Wrong passphrase | authentication failure (tested) |
| Commit burns the session, then send fails | the same session cannot be retried; a new PCZT/alpha is needed (new `RequestStore`) |

---

## 10. Architecture-level gaps

1. Slot allocation is trust-on-first-use/social; the roster binds slots to identities but the
   bootstrap auto-confirms the fingerprint hash. See `DKG-AUTHENTICATION.md`.
2. The main review/signing flow is wired in source, but the built bindings/.so/APK are stale;
   the legacy diagnostics path has no user review; post-sign decoding is absent. See
   `TRANSACTION-REVIEW.md`.
3. No policy engine (limits, allowlists, per-recipient confirmation, velocity).
4. OS auth is conditional: API 30+ and only after the legacy seal is retired; API 24–29 is
   app-level; no StrongBox/attestation. See `ANDROID-KEY-STORAGE.md`.
5. No encrypted database; the UFVK/history, identity seed, and request-store PCZT (until
   erase/TTL) are plaintext.
6. No resharing/recovery protocol; restore ignores the stored birthday. See `RECOVERY-LIMITATIONS.md`.
7. No TLS/Noise on the relay; no rate limit/expiry/memory cap; reject reasons/sizes/timing visible.
8. 84 Rust + 71 JVM tests exist but **none were run**; no instrumentation, no independent audit,
   no reproducible build; the new FFI is not in the checked-in APK.
