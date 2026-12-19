# Demo script — FROST Shared Vault (3:00 max)

**Setup before recording**
- Device A: `frost` emulator, funded vault (0.1249 ZEC), language ҚАЗ or РУС, balance currency ₸.
- Device B: `frost2`, same room passphrase, participant 02, app opened on Signing.
- Relay: `zkf-relay 0.0.0.0:9735` on the host.
- Confirm `ДОСТУПНО` equals the full balance (no "confirming" line).
- Close notifications; portrait lock; screen recorder at 1080p.

**0:00–0:20 — Problem**
"A small shop in Kazakhstan needs two signatures: the owner and the accountant. One phone must never be able to move the money."

**0:20–0:50 — Vault (Device A)**
- Wallet: `0.1249 ZEC`, `≈ … ₸`, `БЛОК … СИНХРОНИЗИРОВАНО`.
- Roles: `01 ВЛАДЕЛЕЦ · 02 БУХГАЛТЕР · 03 РЕЗЕРВ`.
- Say: "2-of-3 threshold, the owner and the accountant can sign, the backup can stay offline."

**0:50–1:15 — Invoice (Device A)**
- Tap **Счёт** → amount `0.001`, memo `Order 42` → **Создать счёт**.
- Show the QR + `0.001 ZEC · ≈ 309 ₸` + `Order 42`.
- "ZIP-321 invoice: the customer scans it and pays the vault directly."

**1:15–1:45 — Pay (Device B as customer or a second wallet)**
- On the payer device: **Отправить** → **Вставить** (invoice URI) → address/amount/memo prefilled.
- Review: full address, memo, fee, total.
- Tap **Подписать распределённо (2-of-3)**.

**1:45–2:20 — Distributed signing (Device A + B)**
- Device B: **Signer: wait for request** → shows the request (order/amount) → Approve.
- Device A: initiator → collect commitments → signature shares → aggregate.
- Say: "The third device is off. Each share stayed on its own phone; the relay only saw ciphertext."

**2:20–2:45 — Proof + broadcast (Device A)**
- Halo2 proof → extraction (size) → txid.
- **Broadcast now** → `lightwalletd accepted the transaction`.
- History: invoice `Order 42` → **PAID**, and the incoming/outgoing row.

**2:45–3:00 — Close**
"Real Zcash testnet, real FROST DKG, real Halo2. Open source, Android, and the merchant loop works end-to-end."

**Fallbacks**
- If funds show "confirming": wait for 10 confirmations before recording (or show the honest state and say it).
- If the relay is unreachable: restart `zkf-relay`, re-open Signing on B.
- If the signer misses the request: B must press "wait" before A starts; retry.
