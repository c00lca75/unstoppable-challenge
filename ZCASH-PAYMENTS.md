# Zcash merchant payments in Unstoppable (Android)

A fork of Unstoppable for the Unstoppable Challenge of the Zcash Build Weekend (19–20 December
2026), on the challenge's "merchant payments" idea. It gives the wallet both halves of a shop
payment:

- **Accept.** A merchant issues an invoice from the ZEC balance screen and shows its QR code.
  The wallet watches for the payment and marks the invoice paid by itself.
- **Pay.** A customer scans any Zcash payment request (ZIP 321) and the wallet pays it exactly
  as written: every payment, every amount, every memo, byte for byte.

Both stay shielded and private: the invoice's QR code holds a fresh shielded address and a
random reference code, nothing about the sale.

## Demo with two phones

1. Install the testnet build (below) on two phones, create a wallet on each, get TAZ on the
   customer's phone from a testnet faucet.
2. Merchant: open ZEC, tap **Invoices**, then **+**. Enter `0.5` and "Two coffees, table 4",
   tap **Create**. The invoice shows a QR code, "Awaiting payment", and its reference code.
3. Customer: tap **Scan** on the main screen and scan the code. **Payment Request** opens
   with 0.5 ZEC, the address and "Payment reference: INV-…". Tap **Pay**.
4. Merchant: once the wallet sees the payment, the invoice says "0.5 ZEC received, 0 of 10 confirmations"; ten
   blocks later it says **Paid**. A partial payment shows **Underpaid** with what is missing,
   and a second payment with the same code is added to it.

## Accepting payments: invoices

On the ZEC balance screen, **Invoices** lists the account's invoices, newest first, each with
its amount and status. A new invoice takes an amount and an optional note.

- **The QR code** is a ZIP 321 request: `zcash:<address>?amount=<ZEC>&memo=<reference>`.
- **The address** is a fresh unified address with an Orchard receiver only, made for this
  invoice, so two customers of the same shop cannot match their payments by address.
- **The reference** is `INV-` and 12 random Crockford base32 characters (60 bits, no I, L, O
  or U, easy to read aloud). It is the whole memo. The memo is encrypted to the merchant, so
  only the merchant's wallet reads it.
- **The note** ("Two coffees, table 4") stays on the phone. It never goes into the QR code,
  the memo or the chain.
- **The status** comes from the payments that reached the wallet with the reference in their
  memo, added up and re-checked every few seconds:
  - **Awaiting payment**: nothing yet.
  - **N ZEC received, k of 10 confirmations**: paid, not settled yet.
  - **Underpaid, N ZEC missing**, or **Paid**, or **Paid, N ZEC extra**: settled.
- While the wallet is still syncing, the screens say that a payment may not show yet.
- Invoices are stored on the device per wallet account and are deleted with the account.

The customer's wallet must keep the memo, as ZIP 321 requires. This fork does (below). A
wallet that drops the memo pays the address, but the invoice cannot see that payment as its
own.

## Paying requests: ZIP 321

Before, Unstoppable read a `zcash:` link with its general address-link parser: it kept one
address and one amount, and treated the memo as text. A request with a binary memo, such as an
invoice id, an order number or an escrow's deposit reference, lost its memo or sent it
changed. A request that pays several addresses kept only the first one.

### What it does

When the scanner or a `zcash:` link gives the wallet a request that has a memo, more than one
payment, or a `req-` parameter, a **Payment Request** screen opens instead of the send form:

- the total, the network fee, and the recipient (each payment on its own row when there are
  several);
- each memo, read by ZIP 302:
  - a text memo is shown as text;
  - a short binary memo (up to 32 bytes, then zeros) is shown as a **payment reference**, a
    code that ties the payment to an invoice or a deal;
  - longer binary data is shown as "Data memo, N bytes";
- the request's `label` and `message`, with every hidden character (bidi overrides, zero-width
  characters) written out as `⟦U+202E⟧`, so a label cannot pose as something else;
- a warning that a reference memo is not text and is sent byte for byte.

The wallet then pays the request through the SDK's own ZIP 321 proposal
(`proposeFulfillingPaymentUri`). The URI given to the SDK is rebuilt from the parsed request
the screen shows: only addresses, amounts and memos, in the order shown. What the person
confirms is what the wallet signs.

A request that cannot be paid opens the same screen with the reason in words: no amount, a
memo on a transparent address, a memo over 512 bytes, an unknown `req-` parameter, and so on.
A plain address link, with or without an amount and a label, still opens the usual send form.

If no server confirms the send but it may have gone out, the screen says so and tells the
person not to pay the request again until they have checked their history.

## Where the code is

| File | What |
|---|---|
| `walletkit-chain-zcash/.../modules/zcashinvoice/` | invoices: the model and status rules (`ZcashInvoice.kt`), the store, the list, new-invoice and invoice screens, the cell on the balance screen |
| `walletkit-chain-zcash/src/test/.../ZcashInvoicesTest.kt` | 9 tests: references, the ZIP 321 link (read back by the parser), statuses, amounts, the stored form |
| `walletkit-chain-zcash/.../core/adapters/zcash/Zip321.kt` | strict ZIP 321 parser, memo reading (ZIP 302), the canonical URI for the SDK, hidden-character reveal |
| `walletkit-chain-zcash/.../modules/send/zcash/request/` | the Payment Request screen and its view model |
| `walletkit-chain-zcash/.../chain/zcash/ZcashChainPlugin.kt` | opens the screen from the scanner and from `zcash:` links (the plugin's deep-link hooks) |
| `walletkit-chain-zcash/.../core/adapters/zcash/ZcashAdapter.kt` | `createProposal(request)`: one proposal for the whole request; `receivedPayments()` for invoices |
| `walletkit-chain-zcash/.../chain/zcash/ZcashNetworkConfig.kt` | one setting for the Zcash network (mainnet, or testnet in a testnet build) |
| `walletkit-chain-zcash/src/test/.../Zip321Test.kt` | 18 tests: the examples of ZIP 321 and its invalid cases, binary memos, the canonical URI |
| `walletkit/src/main/res/values{,-ru}/strings.xml` | the texts, in English and Russian |

### The parser follows ZIP 321 to the letter

- `zcash:` with an address in the path and/or `address.N` parameters; indices 1 to 9999, no
  leading zeros, no index 0; order does not matter.
- A parameter appears at most once per payment; every payment needs an address.
- Amounts: digits, at most 8 decimals, at most 21 000 000 ZEC.
- Memos: base64url without padding, at most 512 bytes, never on a transparent address.
- Percent-escapes only in `label`, `message` and unknown parameters, decoded as UTF-8.
- An unknown `req-` parameter (and `req-asset`, which this wallet does not support) rejects
  the request; other unknown parameters are ignored.
- This wallet pays only requests with an amount; `zcash://` is not a request.

## Build and test

```bash
./gradlew :walletkit-chain-zcash:testDebugUnitTest --tests '*Zip321Test*' --tests '*ZcashInvoicesTest*'
./gradlew detekt :architecture-tests:test
./gradlew :app:assembleBaseDebug
```

Mainnet is the default. A **testnet build** installs as a separate app
(`io.horizontalsystems.bankwallet.zcashtestnet.dev`), syncs from `testnet.zec.rocks` and holds
TAZ:

```bash
./gradlew -PzcashTestnet=true :app:assembleBaseDebug
```

The Zcash SDK in this app ships ARM libraries only, so run the APK on a phone (or an ARM
emulator), not on an x86 emulator.

## Another app on top: ZeroKnowledgeForum escrow

ZeroKnowledgeForum keeps the price of a private deal in a shielded note under a per-deal FROST
2-of-3 key. The buyer's deposit must carry a memo that is a 32-byte hash of the escrow's setup,
so the parties' apps recognise it without anything readable on chain. Its safe card now has
**Pay from another wallet**: a ZIP 321 QR code for exactly that payment. ZeroKnowledgeForum
runs on the Zcash testnet only, so use the testnet build:

1. Install the testnet build on a phone, create or restore a wallet, get TAZ.
2. In ZeroKnowledgeForum, open a deal as the buyer, set up the safe, and wait until the card
   says "Pay … ZEC into the safe".
3. Tap **Pay from another wallet** and scan the code with Unstoppable.
4. Unstoppable shows the amount, the escrow address and "Payment reference: …, binary, sent
   as is". Check that the address ends as the card says, then pay.
5. A few blocks later the safe card shows the money in the safe, exactly as after a payment
   from ZeroKnowledgeForum's own wallet.
