# Security foundation (Phase 1-3): what changed and how to use it

Status: implemented in `frost-core/`, **not built or tested** in this change set
(per instruction). The Android layer must code against the FFI names below.

## Threat model after this change

The relay and the coordinator are both untrusted:

| Threat | Mitigation |
|---|---|
| Coordinator sends a FROST package for a different transaction | Signer rebuilds the intent from the PCZT, compares sighash + intent hash + alpha + session id before signing |
| Coordinator shows a different summary than what is signed | The intent hash is computed locally from the PCZT; the approval binds that exact hash; `commit` re-inspects the stored bytes |
| Participant slot hijack | Per-device Ed25519 identity, signed envelope, roster binding slot → identity, invite bound to slot |
| One device holds two slots | Roster validation rejects duplicate identities (case-insensitive hex) |
| Replay of an old request/package | `<state_dir>/rooms/<room>/requests/*` claim/burn files, `create_new` semantics |
| Nonce reuse after a crash or a retry | In-memory one-shot `Signer` (unchanged) + on-disk session burn before the share is published |
| Foreign / unauthenticated DKG message | Envelope signature + roster membership + ceremony id + roster digest, verified on every message |
| Relay re-attribution or shadowed slot | Envelope signature covers `from`; relay forwards `identity`/`sig` but never verifies; duplicate live slot refused (liveness) |

## New FFI (exact Rust signatures)

```rust
// ---- signer-side review (core, no wallet feature required) ----
inspect_pczt_for_signer(pczt_bytes: Vec<u8>, ak_hex: String, vault_address_hex: String)
    -> Result<SignerTxView, FfiError>

record SignerTxView {
    intent_hash_hex, sighash_hex, network, vault_ak_hex,
    recipient, amount_zat, fee_zat, memo,
    outputs: Vec<SignerOutputView>, unknown_outputs: Vec<String>,
    spends: Vec<SignerSpendView>,
    // additive
    coin_type: u32, consensus_branch_id: u32, tx_version: u32,
    change_zat: u64, memo_unknown: bool, signable: bool, summary: String,
}
record SignerOutputView {
    pool, action_index, recipient_hex, value_zat, memo, memo_known,
    is_change, user_address,
}
record SignerSpendView {
    pool, action_index, alpha_hex, rk_hex, nullifier_hex,
    value_zat: Option<u64>, ours: bool,
}

// ---- gated distributed signing ----
distributed_sign_peek(participant: u16, room_passphrase: String, relay_url: String,
                      share: Arc<Share>, state_dir: String, timeout_secs: u64)
    -> Result<SignRequestView, FfiError>

distributed_sign_commit(participant: u16, room_passphrase: String, relay_url: String,
                        share: Arc<Share>, request_id: String,
                        approved_intent_hash_hex: String, state_dir: String,
                        timeout_secs: u64)
    -> Result<String /* request id */, FfiError>

distributed_sign_reject(participant: u16, room_passphrase: String, relay_url: String,
                        request_id: String, reason: String, state_dir: String)
    -> Result<(), FfiError>

distributed_sign_start_pczt(participant: u16, room_passphrase: String, relay_url: String,
                            pczt_bytes: Vec<u8>, share: Arc<Share>,
                            identity_handle: Arc<IdentityHandle>, state_dir: String,
                            timeout_secs: u64, threshold: u16)
    -> Result<String /* 64-byte signature hex */, FfiError>

record SignRequestView {
    request_id, pczt: Vec<u8>, intent_hash_hex, initiator, threshold,
    session_id, vault_ak_hex,
    // additive
    sighash_hex, summary, fee_zat, amount_zat, recipient, memo,
    outputs: Vec<SignerOutputView>, unknown_outputs: Vec<String>, signable: bool,
}

// ---- nonce safety ----
Signer::sign_with_alpha_checked(package: Vec<u8>, alpha_hex: String,
                                expected_sighash_hex: String) -> Result<Vec<u8>, FfiError>
// legacy Signer::sign_with_alpha is kept and documented unsafe

// ---- device identity (Ed25519, NOT the FROST share) ----
identity_generate() -> Arc<IdentityHandle>
identity_generate_in(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError>
identity_load(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError>
identity_save(handle: Arc<IdentityHandle>, state_dir: String) -> Result<(), FfiError>
identity_public_hex(handle: Arc<IdentityHandle>) -> String
identity_fingerprint(handle: Arc<IdentityHandle>) -> String
identity_fingerprint_of(public_hex: String) -> Result<String, FfiError>
identity_sign(handle: Arc<IdentityHandle>, message_hex: String) -> Result<String, FfiError>
identity_verify(public_hex: String, message_hex: String, sig_hex: String)
    -> Result<bool, FfiError>
identity_sign_domain(handle: Arc<IdentityHandle>, domain: String, message_hex: String)
    -> Result<String, FfiError>
identity_verify_domain(public_hex: String, domain: String, message_hex: String, sig_hex: String)
    -> Result<bool, FfiError>

// ---- authenticated DKG ----
dkg_run_authenticated(participant: u16, room_passphrase: String, relay_url: String,
                      max_signers: u16, threshold: u16,
                      identity_handle: Arc<IdentityHandle>, invite_json: String,
                      timeout_secs: u64, state_dir: String)
    -> Result<Arc<Share>, FfiError>

// ---- roster bootstrap / adoption (vaults without a pre-shared invite or
//      without a roster at all) ----
dkg_run_authenticated_bootstrap(participant: u16, room_passphrase: String, relay_url: String,
                                max_signers: u16, threshold: u16,
                                identity_handle: Arc<IdentityHandle>,
                                state_dir: String, timeout_secs: u64)
    -> Result<Arc<Share>, FfiError>
roster_adopt(participant: u16, room_passphrase: String, relay_url: String,
             share: Arc<Share>, identity_handle: Arc<IdentityHandle>,
             state_dir: String, timeout_secs: u64)
    -> Result<String /* roster summary JSON */, FfiError>
roster_state(state_dir: String, room_passphrase: String)
    -> Result<String /* roster summary JSON or "" */, FfiError>
```

Deprecated but still compiling: `dkg_run`, `distributed_sign_start`,
`distributed_sign_participate`. `distributed_sign_participate` now **refuses**
any request that does not carry a PCZT (blind signing is no longer reachable
through the legacy entry point).

## Required app flow

1. Every device: `identityGenerateIn(stateDir)` once (or restore from backup)
   and show `identityFingerprint` so users can compare out of band.
2. New vault without invites: run `dkgRunAuthenticatedBootstrap` on every
   device at the same time (see "Roster bootstrap" below).
3. New vault with invites: create the roster (slot → identity pub) and one
   signed `Invite` per slot (`Invite::seal`), with `room_id` =
   `distributedRoomId(passphrase)`, then run `dkgRunAuthenticated`.
4. Existing vault created before rosters existed (the funded demo vault): run
   `rosterAdopt` on at least `threshold` devices, show the returned fingerprints
   and compare them out of band, then sign normally.
5. Signers: on the "waiting for request" screen call `distributedSignPeek`.
   The signer must already be waiting **before** the coordinator publishes —
   requests older than the signer's connection are treated as history.
6. Show `SignRequestView.summary` (and `outputs`). If `signable == false`, only
   offer "reject".
7. Approve → `distributedSignCommit(..., approved_intent_hash_hex)`; reject →
   `distributedSignReject`.
8. Coordinator: `distributedSignStartPczt` (one FROST session per randomizer;
   a multi-note payment whose own spends share one `alpha` is signed once and the
   same signature is applied to each of those actions).

## Roster bootstrap (`dkgRunAuthenticatedBootstrap`)

There is no pre-shared invite, so each device publishes a signed roster hello
`{slot, identity_pub}` bound to the room id and to a ceremony id derived from the
room id and the ceremony parameters (so every device agrees without a
coordinator). A hello is accepted only if:

* the relay envelope is signed by the identity it names, and it arrives from the
  slot it claims;
* room, purpose and ceremony id match exactly;
* no slot is bound to two identities and no identity holds two slots.

When all `max_signers` slots answered, the normal authenticated DKG runs and the
final roster (slot → identity, verifying shares, transcript digest) is persisted.

**Trust assumptions:** each slot is cryptographically owned by one device
identity, and the binding is visible as a fingerprint — but *slot allocation is
social*. Nothing proves "one person, one device": one participant can occupy two
slots with two identities, and the relay cannot prevent it. Compare fingerprints
out of band before funding. A ceremony is identified by the room and its
parameters, so restarting with a **different** device set requires a new room
passphrase (or an explicit state wipe).

## Roster adoption (`rosterAdopt`) for pre-roster vaults

Devices exchange signed hellos that also carry the vault group key and their
FROST verifying share. A hello is accepted only when it reports the same group
key as the local share, its verifying share equals the one this vault's public
key package holds for that slot, slots and identities are distinct, and at least
`threshold` devices took part. Bindings are **never changed**: a later run may
add slots that are still missing, but rebinding an existing slot is refused (wipe
the roster explicitly to start over). The returned JSON summary lists per-slot
fingerprints (`rosterHashHex`, `threshold`, `maxSigners`, `slots`, `adopted`,
`missing`); `rosterState` returns the same JSON for an existing roster, or an
empty string.

## Signing request privacy

`distributedSignStartPczt` no longer puts the PCZT on the relay. The published
`sreq` payload is:

```json
{ "v": 3, "purpose": "sign-request", "initiator": 2,
  "session_id": "<hex>", "enc": "<hex nonce||ciphertext>" }
```

`enc` is XChaCha20-Poly1305 under the **room key** (the same Argon2-derived key
already used to seal DKG transport keys). The plaintext is one JSON object with
the PCZT bytes, intent hash, shielded sighash, alpha, vault key, roster hash and
thresholds. AEAD associated data is
`"zkf-sreq-v1|<room id>|<request id>"`, so a ciphertext cannot be moved to
another request id or replayed in another room; `distributedSignPeek` decrypts
and refuses on any AEAD failure. Hex is used instead of base64 to avoid a new
dependency (same secrecy). Reject/commit/share messages contain no transaction
data and stay in clear.

The relay therefore sees only: room id, message kind, sender slot, request id,
sequence number, and ciphertext. It never sees outputs, amounts, memos,
nullifiers, recipients or viewing material.

## Stored request payloads (retention)

The inspected PCZT is persisted so `commit` can re-verify the bytes the user
approved, but it is short-lived:

* `distributedSignPeek` sweeps the room's request directory and drops the stored
  PCZT from records older than **24 h** (`REQUEST_PAYLOAD_TTL_SECS`); the record
  and burn markers stay, so an old request id still cannot be replayed;
* a successful `commit` deletes the PCZT immediately and keeps only
  `{request_id, session_id, burned}` plus the burn markers;
* a `reject` deletes the PCZT but keeps the request id as rejected (the session
  id is not burned, so the same transaction can be inspected again).

## Legacy signing path (review-only)

`distributedSignParticipate` no longer accepts a request just because it mentions
a PCZT. It inspects the PCZT itself and refuses unless the intent is fully
verifiable (no unknown outputs), the request `message` is the PCZT's shielded
sighash, the request `alpha` is the randomizer shared by this vault's spends, the
local share is for the requested slot, and the received signing package signs
exactly that sighash and names only participants of this vault's public key
package. It still has no roster or identity binding: use peek/commit.


## Intent hash

```
hash = SHA-256(b"zkf-frost-tx-intent-v2" ||
    u8 version(2) || 32 ak || u32 coin_type || u32 branch_id || u32 tx_version ||
    32 sighash || u64 fee ||
    u32 outputs, each: u8 pool || u32 action || 43 recipient || u64 value ||
                       u8 memo_known || bytes memo || u8 is_change || bytes user_address ||
    u32 unknown_count, each: bytes reason)
```

Everything inside is derived from the PCZT (never from the coordinator). Fee is
`Σ input values − Σ output values`. Change means "output to the vault address
the caller passed". Any redacted recipient/value, any transparent or Sapling
data, any value-moving output whose memo cannot be decrypted, and any foreign
spend with a value, add an `unknown_outputs` entry, which makes
`is_signable() == false` and makes peek/commit refuse.

## Replay and restart semantics

```
<stateDir>/rooms/<roomId>/roster.json
<stateDir>/rooms/<roomId>/requests/<requestId>.json       (peeked record + PCZT)
<stateDir>/rooms/<roomId>/requests/<requestId>.committed  (burn marker)
<stateDir>/rooms/<roomId>/requests/<requestId>.rejected
<stateDir>/rooms/<roomId>/requests/<sessionId>.session    (burned package)
```

- `peek` refuses a request id that was ever seen, including after a restart.
- `commit` burns the session id and the request id **before** publishing the
  share; a second commit, a parallel commit, or the same package under a fresh
  request id is refused.
- `reject` does not burn the session, so the same transaction may be inspected
  again later.
- The stored PCZT is deleted on commit/reject and expires after 24 h on `peek`;
  the ids and burn markers stay forever, so replay stays blocked.
- If a session dies after `commit` but before aggregation, the package cannot be
  signed again by this device; the coordinator must rebuild the transaction
  (new `alpha`, new PCZT).

## Residual risks / limits (documented, not fixed)

1. **Memo visibility.** A signer can only decrypt an output note when the PCZT
   carries the outgoing cipher key (`OvkPolicy::Sender`, which our wallet uses).
   Otherwise a value-moving output is refused, not silently approved.
2. **Network label.** ZIP-32 coin type `1` is shared by testnet and regtest, and
   the PCZT does not carry a network id beyond coin type + branch id. The
   `network` string is advisory; `coin_type` and `consensus_branch_id` are
   exposed and are also inside the intent hash.
3. **Change detection** uses the Orchard address given by the caller and, when the
   caller holds the vault's full viewing key, the vault's internal-scope address
   (diversifier 0). Change to any other internal address is displayed as a payment
   (the safe direction).
4. **One randomizer per session.** A payment may spend several notes, but all of
   this vault's spends must share one `alpha` (then one FROST signature verifies
   for each of those actions). Own spends with different randomizers are refused
   rather than partially signed. From NU6.3 a wallet change output in an Orchard
   bundle comes with its own spend of the vault, so such a payment has two
   randomizers and is refused until a session can sign several.
5. **Relay envelope `seq`** is assigned by the relay after signing, so it is not
   covered by the signature. It is ordering metadata only; the request id,
   session id, roster and intent hash carry the security.
6. **Duplicate slot rejection** is liveness only (an attacker can occupy a slot
   with a big room log or block a peer). Authentication is always the roster.
7. **PCZT inspection tests** are limited by the fixtures available; the positive
   path on real bytes is exercised only when `test-pczt.bin` is present.
8. **Identity key storage** is a `0600` JSON file in the app-private state dir,
   not a hardware keystore. Replacing it changes the fingerprint and breaks the
   roster binding (which is the point), but it is not hardware-protected.
9. **Roster bootstrap slot allocation is social.** Each slot is bound to one
   identity and shown as a fingerprint, but nothing prevents one person or group
   from occupying several slots with several devices. Fingerprints must be
   compared out of band; the ceremony id is parameter-derived, so changing the
   device set needs a new room passphrase.
10. **Adoption quorum.** `rosterAdopt` accepts when `threshold` devices answered
    with consistent group key and verifying shares. A device that joins after the
    settle window is not bound in that run; run adoption again to add it (existing
    bindings never change). A malicious quorum cannot bind an absent slot without
    that slot's device identity, but it can refuse to proceed (liveness).
11. **Relay metadata.** Even with the encrypted request, the relay still learns
    room id, sender slot, request id, timing and message sizes. Sizes of the
    ciphertext reveal the PCZT length; that is not the transaction content.
    A `reject` reason travels in clear (it must never contain transaction data).
12. **Retention.** Stored PCZT payloads are dropped after 24 h or immediately on
    commit/reject, but the operating system, backups or a crash dump may retain
    earlier copies. The request directory should live in the app's private,
    non-backed-up storage.

## Compatibility impact

- **Vaults / shares / backups:** unchanged. `Share` serialization, the Orchard
  FVK/address derivation and the PCZT/sighash pipeline are untouched.
- **Rosters are new state**: a vault created with the legacy `dkg_run` has no
  roster, so the gated APIs will refuse until an authenticated DKG is run.
  Legacy signing remains possible only through the legacy functions (which no
  longer sign anything without a PCZT).
- **Relay protocol** gained two optional JSON fields (`identity`, `sig`) and a
  duplicate-slot refusal. Old clients keep working (fields absent).
- **Cargo:** `sha2` is no longer behind the `wallet` feature; `ed25519-dalek 2`
  is a new dependency (see the comment in `frost-core/Cargo.toml`). No existing
  crypto crate version changed. `Cargo.lock` must be regenerated by the next
  build.
