# Frost Wallet — Security Documentation

**Snapshot:** 2026-12-19 **22:15** (+05). The review-first flow, encrypted requests,
roster-bound DKG/adoption, hard review gate and legacy-seal retirement are now **wired in
source**. Read-only review; no build/tests were run. The checked-in UniFFI bindings/.so/APK
(20:19/20:24/20:25) predate this code; the demo APK cannot exercise the new FFI until a rebuild.
84 Rust tests and 71 Android JVM tests exist; none were run.

| Document | What it covers |
|---|---|
| [`THREAT-MODEL.md`](THREAT-MODEL.md) | Assets, actors, trust boundaries, scenarios (S1–S25), guarantees by class, top residual risks |
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | Components, trust boundaries, key hierarchy, DKG/signing flows, data at rest/in transit |
| [`TRANSACTION-REVIEW.md`](TRANSACTION-REVIEW.md) | Intended PCZT review/intent flow, what is implemented vs wired, requirements R-TR-1..10, defects |
| [`DKG-AUTHENTICATION.md`](DKG-AUTHENTICATION.md) | Identity/roster bootstrap and adoption, signed envelopes, slot-allocation risk, requirements |
| [`ANDROID-KEY-STORAGE.md`](ANDROID-KEY-STORAGE.md) | Keystore, AES-GCM, Argon2id/XChaCha20, auth-bound key, legacy seal bypass, migration/invalidation, OS vs app |
| [`RECOVERY-LIMITATIONS.md`](RECOVERY-LIMITATIONS.md) | Lost device/share, backups, Keystore loss, no reshare/social recovery, birthday/restore issue |
| [`KNOWN-LIMITATIONS.md`](KNOWN-LIMITATIONS.md) | The full L-1..L-60 list by severity, plus what is *not* a limitation |
| [`INDEPENDENT-REVIEW-2026-12-19.md`](INDEPENDENT-REVIEW-2026-12-19.md) | Independent review: what landed, what is wired, overclaims, defects D-1..D-26, missing tests, compatibility |
| [`../../SECURITY_FIXES.md`](../../SECURITY_FIXES.md) | Finding | before | after (implemented/primitive/absent) | evidence | residual risk |

## Status vocabulary (used everywhere)

- **Implemented + wired** — code exists and the app path uses it.
- **Wired (source)** — the app path calls it; not necessarily present in the checked-in APK
  (bindings/.so/APK stale) and not executed.
- **Primitive** — code exists but the app does not use it (tests/diagnostics only).
- **Absent** — no code.
- **Verified** — not claimed anywhere: no build, tests, clippy, fmt, or git operations were run.

## The three sentences that matter

1. The cryptographic core (FROST, nonces, AEAD, PCZT/`rk`, proofs) is real. The new
   intent/identity/roster/review code has 84 Rust tests + 71 JVM tests in source; **none were run**
   for this review.
2. The review-first signer, encrypted requests and roster-bound DKG are **wired in source**, but
   the checked-in bindings/.so/APK are stale; the demo APK fails closed. The legacy diagnostics
   path has no user review and is not the main flow.
3. Do not claim "blind signing is gone", "OS-enforced auth", or "slot occupancy is prevented"
   unconditionally: the legacy path has no user review; OS enforcement is API 30+ and only after
   legacy-seal retirement; roster slot allocation is trust-on-first-use and the bootstrap
   auto-confirms fingerprints. Rebuild and run the tests before any external claim.
