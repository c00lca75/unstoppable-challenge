# Frost Wallet

**A shared Zcash treasury for teams: M-of-N FROST signing, device identities, and a review screen that shows every signer what they are about to sign.**

Frost Wallet is an Android wallet for shielded Zcash where the spending key does not exist on any single device. A company creates a 2-of-3 (or 3-of-4, 3-of-5, 4-of-5) vault over the network; each participant holds one share. Any M devices can approve a payment, the rest may stay offline. Before a share is used, the signing device parses the transaction locally, shows the recipient, amount, fee, memo, change and any output it cannot verify, and refuses to sign unknown outputs.

Built for the Zcash Build Weekend 2026 (Unstoppable challenge). Testnet only.

---

## Team

Independent developer, Kazakhstan. Built with AI assistance (see **AI disclosure**).

## Description

Zcash has no on-chain multisig for shielded funds. Frost Wallet implements threshold signing off-chain with FROST over RedPallas, keeps funds in Orchard/Ironwood, and adds the operational layer a team needs: device identities, a vault roster, invoices with ZIP-321, payment history, and a fiat display in KZT/USD.

The product question it answers: *who can move the company money, and how do the other signers know what they are approving?*

## Zcash integration

- **FROST (RedPallas, BLAKE2b-512)** via `reddsa` / `frost-core`, randomized with the PCZT `alpha`.
- **Distributed DKG** over a relay: 2-of-3 through 4-of-5, every participant derives the same vault key and address.
- **PCZT** (the exact `librustzcash` revision used by the Unstoppable SDK): proposals, per-action signing, signature application.
- **Orchard and Ironwood** shielded pools, including spendable balance across both.
- **Halo 2** proof generation and transaction extraction before broadcast.
- **lightwalletd** sync over gRPC, wallet database in SQLite.
- **ZIP-321** invoices with amount and memo, rendered as QR.
- Testnet only. Mainnet transactions are refused by the review policy.

## What works today

| Area | Status |
|---|---|
| In-process DKG, local 2-of-3 demo | Working |
| Distributed DKG over relay, 2-of-3 and 3-of-5 | Working (testnet) |
| Real shielded send signed by two devices | Working (testnet tx broadcast and mined) |
| ZIP-321 invoices, memo, history | Working |
| Balance in ZEC / KZT / USD | Working (CoinGecko, demo fallback labelled) |
| Transaction review before signing | Implemented; device validation in progress |
| Device identity + vault roster | Implemented; adoption of pre-roster vaults in progress |
| Encrypted signing requests | Implemented |
| Replay protection, one-shot nonces | Implemented |
| Biometric / device-credential gate | Implemented (OS-enforced on API 30+) |
| Share backup / restore, view-only | Working |
| Recovery of a share on a new device | Partial: identity is not yet in the backup |
| Invoice reconciliation (expiry, reorg, double-pay) | Not implemented |

See `STATUS.md` for the dated, verified/partial/not-verified breakdown and `docs/security/` for the threat model and known limitations.

## Architecture

```
Android app (Kotlin, plain Views)
  Store.kt            account + shares sealed at rest, Keystore wrap, audit chain
  SecurityBridge.kt   single FFI choke point (fails closed if bindings are missing)
  MainActivity.kt     screens, review/approve/reject, invoices, history
        │ UniFFI / JNA
frost-core (Rust)
  distributed.rs      DKG, roster-bound signing, encrypted requests
  identity.rs         Ed25519 device identity, envelopes
  roster.rs           vault roster, invites, transcript
  intent.rs           canonical transaction intent + PCZT inspection
  request_guard.rs    durable claim/burn/replay store
  pczt.rs             Orchard/Ironwood parsing
  wallet_api.rs       lightwalletd sync, proposals, broadcast
  relay.rs            untrusted TCP message log
```

Trust boundaries: the relay is untrusted for content (requests are encrypted with the room key), lightwalletd is untrusted for the view, the coordinator is untrusted by signers, and the auditor is view-only.

## Design

Monochrome UI after the Fold wallet prototype, dark by default with a light theme in Settings: Geist with Geist Mono for every number, pill buttons, grouped lists, bottom sheets for every dialog, review-first screens. Tokens, components and screen decisions: `docs/design/DESIGN_SYSTEM.md`; Android factories in `ui/FrostUi.kt`.

<p>
<img src="docs/design/screenshots/home.png" width="240" alt="Home">
<img src="docs/design/screenshots/send.png" width="240" alt="Send">
<img src="docs/design/screenshots/review.png" width="240" alt="Signer review">
<img src="docs/design/screenshots/review-refused.png" width="240" alt="Signer review, refused">
</p>
<p>
<img src="docs/design/screenshots/history.png" width="240" alt="History">
<img src="docs/design/screenshots/settings.png" width="240" alt="Settings">
<img src="docs/design/screenshots/participants.png" width="240" alt="Participants">
<img src="docs/design/screenshots/sheet-delete.png" width="240" alt="Delete sheet">
</p>
<p>
<img src="docs/design/screenshots/light-home.png" width="240" alt="Home, light theme">
<img src="docs/design/screenshots/light-send.png" width="240" alt="Send, light theme">
<img src="docs/design/screenshots/light-review.png" width="240" alt="Review, light theme">
<img src="docs/design/screenshots/light-settings.png" width="240" alt="Settings, light theme">
</p>

Rendered with Robolectric from the app code and a seeded test vault, not phone captures.
The same APK with the Rust core also ran on an Android 11 emulator, in both themes, and
co-signed a 2-of-3 payment with a participant run on the host (the note was made up: no testnet
funds); those captures are in [`docs/design/DESIGN_SYSTEM.md`](docs/design/DESIGN_SYSTEM.md#on-an-emulator).

<p>
<img src="docs/design/screenshots/device-home.png" width="200" alt="Home on the emulator">
<img src="docs/design/screenshots/device-light-settings.png" width="200" alt="Settings, light, on the emulator">
<img src="docs/design/screenshots/device-cosign-review.png" width="200" alt="Reviewing a payment request on the emulator">
<img src="docs/design/screenshots/device-cosign-signed.png" width="200" alt="Signature share sent from the emulator">
</p>

## Security model in one paragraph

Each slot in a vault is bound to an Ed25519 device identity; DKG and signing messages are signed and checked against the roster. A signing request carries the PCZT encrypted to the room; the signer decrypts it, derives the intent (outputs, amounts, fee, memo, change, unknown outputs) locally, compares the intent hash with the request, and only then signs a FROST package whose message equals the inspected sighash. Approvals are memory-only and single-use. Request and session ids are burned durably before a share is published. The wrap secret that decrypts shares is sealed by an Android Keystore key that demands biometric or device-credential authentication on every use (API 30+).

Roles (Director / Accountant / Backup / Auditor) are **application policy**, not cryptographic enforcement: any M shares can sign. This is stated in the app and the docs.

## Installation

Prerequisites: Rust 1.80+, Android SDK with NDK, JDK 17, Gradle 8.7.

```bash
# Rust library + tests
cd frost-core
cargo build --features wallet
cargo test  --features wallet

# Android native library (x86_64 emulator by default; set ABIS=arm64-v8a for a device)
cd ..
./android/build_native.sh

# APK
./android/build_apk.sh
```

The checked-in UniFFI Kotlin bindings were generated from the Rust library; regenerate them after changing the FFI:

```bash
cd frost-core
cargo run --bin uniffi-bindgen -- generate \
  --library target/debug/libfrost_core_prototype.so \
  --language kotlin --out-dir ../android/app/src/main/java --no-format
```

## Running

Start the relay on the host:

```bash
cd frost-core
cargo run --features wallet --bin zkf-relay -- 0.0.0.0:9735
```

Emulators reach it at `10.0.2.2:9735`. Install the APK, create a vault (distributed DKG) or restore a share, and set a device PIN: the wallet refuses to use a share without device authentication.

## Testing

- Rust: **84 tests**, all passing with `cargo test --features wallet`.
- Android JVM: **75 tests**, all passing with `./gradlew testDebugUnitTest`.
- Coverage includes: package/message mismatch, nonce one-shotness, replay across restart, request erasure and TTL, roster bootstrap/adoption, duplicate slots and identities, encrypted request tampering, PCZT inspection and unknown-output refusal, role and approval state machines.

There is no external audit. Do not use with real funds.

## Limitations

- Testnet only; mainnet signing is refused.
- No external security audit; validator/relay assumptions are documented.
- Identity recovery is not in the share backup yet; a restored device gets a new identity and must be re-admitted to the roster.
- Invoice status is a heuristic (amount + height); no expiry, reorg handling or double-payment protection yet.
- One vault per install; no reshare/repair.
- Roles are app-level; colluding M shares can always sign.
- The relay sees metadata (room, slot, request id, size, timing); reject reasons are clear text.

## Roadmap

1. Finish device validation of the review-first flow (a funded vault, a real phone, testnet confirmation) and sign several randomizers per session, which NU6.3 change outputs need.
2. Identity backup / re-admission so a share can be restored on a new device.
3. Invoice reconciliation: memo matching, expiry, reorg, double-pay.
4. Multi-vault, device management, audit export.
5. External audit, then a mainnet gate.

## AI disclosure

Parts of the implementation and documentation were produced with AI assistance (code generation, review, and security analysis). All cryptographic primitives come from established libraries (`reddsa`, `frost-core`, `orchard`, `librustzcash`); the surrounding protocol, wallet and UI were written for this project.

## Licenses

Original code: MIT (see `LICENSE`). Dependencies keep their own licenses: `librustzcash`/`orchard` (MIT/Apache-2.0), `reddsa`/`frost-core` (MIT/Apache-2.0), Geist and Geist Mono fonts (SIL OFL 1.1), Unstoppable design references used with attribution. No upstream code is vendored except the documented `walletkit-patch` shim.
