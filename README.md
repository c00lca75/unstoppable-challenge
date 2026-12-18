# Zcash merchant payments for Unstoppable (Android)

A fork of the [Unstoppable wallet](https://github.com/horizontalsystems/unstoppable-wallet-android)
for the Unstoppable Open-Source Challenge of the Zcash Build Weekend (19–20 December 2026).
The original README of Unstoppable is kept in [UNSTOPPABLE-README.md](UNSTOPPABLE-README.md).

## 1. Team

- _TODO: names and Telegram handles of the team members, as registered on Luma._

## 2. Project Description

A shop that wants to take ZEC needs two things from a wallet: a way to ask for a payment and a
way to know it arrived. A customer needs a wallet that pays such a request exactly as written.
This fork adds both to Unstoppable:

- **Invoices (merchant side).** On the ZEC balance screen, **Invoices → +**: enter an amount and
  a private note, get a QR code. The wallet adds up the payments that carry the invoice's
  reference and marks it **Paid** after 10 confirmations, or **Underpaid / Paid, N extra**.
- **Payment requests (customer side).** Scanning a ZIP 321 request opens a **Payment Request**
  screen: every payment, amount and memo of the request is shown and paid byte for byte.
  Before, Unstoppable kept one address and one amount and treated the memo as text, so the
  reference of an invoice was lost or changed.
- **Testnet build.** Unstoppable is mainnet-only; `-PzcashTestnet=true` builds a separate app
  that runs on the Zcash testnet, so the whole flow can be tried with free TAZ.

Details, the screens and the code map: [ZCASH-PAYMENTS.md](ZCASH-PAYMENTS.md).

## 3. Zcash Integration

- **ZIP 321** payment URIs: a strict parser (indexed payments, base64url memos, `req-`
  parameters, all invalid cases of the ZIP), and payment through the Zcash SDK's
  `proposeFulfillingPaymentUri`, from a canonical URI rebuilt from what the screen shows.
- **ZIP 302** memos: text, a short binary payment reference, or longer data, each shown as such.
- **Shielded by default**: each invoice gets a fresh unified address with an Orchard receiver
  only (`getCustomUnifiedAddress`), so customers of one shop cannot link their payments by
  address. The memo holds only a random code (`INV-` + 12 Crockford base32 characters); what
  the sale was stays on the merchant's phone. ZIP 219 (no new Sapling deposits) is respected
  on every payment path.
- **Payment detection** from the wallet's own decrypted transactions and memos, with
  confirmations counted from the chain tip.

## 4. Installation

Prebuilt APK (testnet, debug): _TODO: link to the release asset._ It installs next to a
regular Unstoppable as `io.horizontalsystems.bankwallet.zcashtestnet.dev`. The Zcash SDK ships
ARM libraries only: use an Android 8.1+ phone or an ARM emulator, not an x86 emulator.

To build it yourself you need JDK 17+ and the Android SDK (platform 37, build tools 37.0.0):

```bash
git clone https://github.com/c00lca75/unstoppable-challenge && cd unstoppable-challenge
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew -PzcashTestnet=true :app:assembleBaseDebug
adb install app/build/outputs/apk/base/debug/app-base-debug.apk
```

Without `-PzcashTestnet=true` the same command builds the mainnet wallet.

## 5. Running the Project

Two phones with the testnet build, one merchant, one customer:

1. On both, create a wallet and enable ZEC. Get TAZ on the customer's phone from a Zcash
   testnet faucet.
2. Merchant: open ZEC → **Invoices** → **+**, enter `0.5` and a note, tap **Create**.
3. Customer: tap the scan button on the balance screen and scan the invoice's QR code. Check
   the amount and the "INV-…" memo on **Payment Request**, tap **Pay**.
4. Merchant: the invoice shows the payment with its confirmations, then **Paid**.

Invoices can also be shared as a `zcash:` link (**Share** / **Copy**) and paid from any wallet
that implements ZIP 321 with memos.

## 6. Testing

```bash
./gradlew :walletkit-chain-zcash:testDebugUnitTest --tests '*Zip321Test*' --tests '*ZcashInvoicesTest*'
./gradlew :walletkit:testDebugUnitTest --tests '*AddressUriParser*'
./gradlew detekt :architecture-tests:test
```

- `Zip321Test` (18): the examples and invalid cases of ZIP 321, binary memos, the canonical URI.
- `ZcashInvoicesTest` (9): references, the invoice link read back by the parser, every status,
  amount input, the stored form.
- `AddressUriParserZcashRequestTest` (4): the send form refuses a request it would truncate and
  sends it to the Payment Request screen instead.

## 7. Project Limitations

- Tested by unit tests and builds only; the end-to-end flow needs real devices (no ARM emulator
  was available while building it).
- A payer's wallet that drops the memo pays the address, but the invoice cannot tell that the
  payment is its own.
- Invoices live on one phone; there is no export, sync between devices or point-of-sale API.
- Status is polled every 5 seconds while the screens are open; there is no notification.
- If the wallet is not synced when an invoice is created, it uses the wallet's standing
  Orchard address instead of a fresh one.

## 8. Demo

- Video: _TODO: link to the post in the Telegram submission topic._
- App: _TODO: link to the APK._

## What was built before and during the event

Everything in this fork on top of upstream commit `f177108` was written for this challenge:
the ZIP 321 parser and Payment Request screen, the testnet build, the send-form guard, and the
invoices. Ideas reused from the team's earlier ZeroKnowledgeForum project (a FROST 2-of-3
escrow on Zcash): a memo carries only a reference, never deal details; one fresh address per
deal. ZeroKnowledgeForum can be paid from this wallet too; see
[ZCASH-PAYMENTS.md](ZCASH-PAYMENTS.md#another-app-on-top-zeroknowledgeforum-escrow).

**AI use.** The code, tests and documentation of this fork were written with Claude Code
(Anthropic) working under the team's direction; the team chose the features, reviewed the
result and tested it. Unstoppable is MIT-licensed; this fork keeps that license.
