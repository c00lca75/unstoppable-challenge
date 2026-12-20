# Frost Wallet design system

Interactive mock-up of the screens (dark / light, clickable): the "Frost Wallet redesign" canvas.

The ideas come from the **Fold** wallet prototype: its monochrome surfaces, mono numerals,
pill buttons, floating tab bar with a separate action button, step dots, blur-to-reveal
secrets and addresses with strong ends. They were adapted to a threshold treasury. Fold's
name, logo and copy are not used. Frost has its own mark: three dots, two filled, for
"2 of 3".

## Principles

1. **Numbers are mono.** Every amount, address, hash, fingerprint and the PIN pad use Geist Mono
   with tabular figures. Amounts are never rounded: `FrostFormat.zec` keeps all 8 decimals and
   trims trailing zeros down to 4.
2. **One bright thing per screen.** The primary action is the inverted pill: light on dark,
   dark on light. Everything else is a surface (`s1`/`s2`) or text.
3. **People compare the ends.** An address is always shown in full. The first and last 6
   characters are strong and the middle is weak (`FrostUi.addressSpan`).
4. **Security is shown in the interface, not only in the docs.** The review screen lists what
   this phone checked. A refusal replaces the Approve button. The roster hash is read aloud
   before the phone signs. Limits are stated: roles are app policy, the identity is not in the
   backup yet, and the vault is testnet only.
5. **Colour carries meaning only.** Green means received or checked, red means refused or
   rejected, yellow means caution or testnet. Status never depends on hue alone: there is
   always a word or an icon.

## Tokens

| Token | Dark | Light | Use |
|---|---|---|---|
| `fw_bg` | `#111214` | `#F7F7F5` | window |
| `fw_s1` | `#191A1D` | `#FFFFFF` | cards, tab bar |
| `fw_s2` | `#232428` | `#EEEEEB` | muted cards, chips, secondary button |
| `fw_s3` | `#2A2B30` | `#E2E2DE` | disabled, inactive dots |
| `fw_border` | `#303136` | `#DADAD6` | 1dp card stroke, dividers |
| `fw_text` | `#F5F5F3` | `#17181B` | primary text |
| `fw_text2` | `#92949A` | `#66696F` | secondary text (≥ 4.5:1 on `bg`) |
| `fw_green` | `#5CC98B` | `#1F7A4D` | received, checks passed |
| `fw_red` | `#F0716B` | `#C2362F` | refused, rejected, badges |
| `fw_yellow` | `#E7C46B` | `#8A6100` | testnet, caution |
| `fw_accent` / `fw_on_accent` | `#F5F5F3` / `#111214` | `#17181B` / `#FFFFFF` | primary pill, action button |

Text on a red badge uses `fw_on_accent`, not white: white on `#F0716B` is 2.9:1.

| Dimension | Value |
|---|---|
| Screen padding | 20dp |
| Card radius | 18dp; field 14dp; sheet 24dp |
| Button | 52dp pill (small: 38dp) |
| Tab bar | 66dp pill, floating 16–18dp above the bottom, with a separate 66dp round action button |
| Avatar / list icon | 40dp circle |
| Touch target | ≥ 44dp |

Type: Geist 400/500/600 (text), Geist Mono 400/500 (numbers). Both fonts are under the SIL OFL 1.1
licence and cover Latin and Cyrillic, Kazakh letters included. The tenge sign `₸` is not in Geist
and falls back to the system font. Sizes: balance 40sp, payment amount 38sp, screen title 28sp,
body 15sp, caption 13sp, mono details 13sp.

## Components (Android)

All screens are built in code, so the components are factories in
`android/app/src/main/java/io/frostun/wallet/ui/FrostUi.kt`:

| Need | Call |
|---|---|
| Main action | `primaryButton(ctx, "Approve with PIN") { … }` |
| Second action | `secondaryButton(ctx, "Reject") { … }` |
| Row/banner action | `smallButton(ctx, "Review") { … }` |
| Quiet action | `textButton(ctx, "Back up later") { … }` |
| Card | `card(ctx)`, `card(ctx, CardStyle.MUTED)`, `card(ctx, CardStyle.DANGER)` |
| Review line | `detailRow(ctx, "Fee", "0.0001 ZEC")` |
| Amount | `amount(ctx, zat)`, which renders the exact value from zatoshi |
| Address | `addressText(ctx, ua)`: full, selectable, ends strong |
| Status chip | `chip(ctx, "testnet", outline = true, mono = true)` |
| Onboarding progress | `stepDots(ctx, total = 4, current = 1)` |
| PIN | `pinDots(ctx, filled = 3)` |
| Dialog | `FrostSheet(ctx)`: a bottom sheet with the `AlertDialog.Builder` calls (see below) |

The rules have no Android dependency and live in `FrostFormat.kt`
(`zec`, `signedZec`, `groupHex`, `shortAddress`, `addressParts`), covered by `FrostFormatTest`.

XML resources: `res/values/colors.xml` (`fw_*`, both sets), `dimens.xml`, `themes.xml`
(`Theme.FrostWallet` dark, `Widget.FrostWallet.Button[.Secondary|.Danger]`,
`TextAppearance.FrostWallet.*`; the theme is DayNight), `values-notnight/colors.xml` (the same
`fw_*` names pointing at the light set),
`res/font/geist*.xml`, and drawables `fw_btn_primary`, `fw_btn_secondary`, `fw_card*`, `fw_field`,
`fw_chip*`, `fw_nav_bar`, `fw_fab`, `fw_avatar`, `fw_pin_dot_*`, `fw_sheet`, `fw_sheet_top`
(the bottom sheet: rounded top, hairline border), `fw_btn_danger` (red pill) and `fw_toast`
(the notice pill). No drawable has a literal colour: pressed states use `fw_accent_pressed` and
`fw_red_pressed`.

Light and dark: `values/colors.xml` holds the dark tokens and `values-notnight/colors.xml` maps
every `fw_*` name to the light set, so a drawable or a `FrostUi` call never chooses a theme.
Settings → Appearance offers Dark (the default), Light and System; `Appearance.kt` stores the
choice and hands it to AppCompat (`FrostApp` applies it at start-up). `MainActivity` handles
`uiMode` itself, so when the mode flips it rebuilds the activity, returns to Settings, and sets
dark or light status and navigation bar icons. The theme makes every
`MaterialButton` an inverted 52dp pill without changing the code that creates it.

## Screens

| Screen | Key decisions |
|---|---|
| Home | Mono balance with a hide toggle; fiat line ZEC → USD · KZT; two cards (Orchard/Ironwood pools, signers "2 of 3" with online dots); **pending-approval banner** above the tabs; Activity / Invoices; floating tab bar (Home, Approvals with badge, Signers) and an action button that opens Send / Receive / Invoice. |
| Review before signing | Requester and device fingerprint; exact amount; full recipient with strong ends; memo; details (network, fee, change, spends, outputs); "Checked on this phone" list and intent hash; **Reject** and **Approve with PIN**. In the refused state a red card explains why and the only button is "Reject and tell Director". |
| Receive | Pool/network chip; QR on a white rounded card with the Frost mark; full UA with strong ends; Copy / Share / Invoice; testnet warning. |
| Signers | Threshold "2 of 3"; roster with role, slot, fingerprint, online state; auditor marked view-only; **compare roster hash in person** (4×4 mono blocks) before this phone signs; the roles-are-policy note. |
| Create vault | Step dots; 2 of 3, 3 of 4, 3 of 5 and 4 of 5 as cards with dot diagrams; consequences spelled out (who can send, how many can be lost, collusion risk). |
| Device PIN | Six hollow dots, mono keypad, fingerprint chip. |
| Share backup | Blurred code grid until "Tap to reveal"; rules with icons; honest note that the identity is not in the backup yet; "I saved it" stays disabled until revealed. |
| Send | Recipient card with validation line (pool, network) and scan; amount typed on a mono keypad, fiat and fee under it; `Max`; encrypted memo with a byte counter; who approves next; the button explains why it is disabled (no amount, more than the vault holds). |
| Signing progress | Vertical stepper: built → approvals (waiting for N more) → FROST signature → Halo 2 proof → broadcast → mined; txid card once broadcast; "Withdraw the request" while waiting. |
| New invoice | Amount and purpose (becomes the memo); QR with the ZIP 321 link; the link itself with the parts that matter in strong text; an honest note that only the amount is matched today. |

## Ready-made screens (Android)

`ui/ReviewScreen.kt` and `ui/ProgressScreen.kt` build whole screens from plain models in
`ui/ScreenModels.kt`. The signer's review is wired in `MainActivity.showSignerReview`:

```kotlin
val model = SignerReviewMapping.model(
    view, ctx.request, decision, extraReasons,           // inspected PCZT, request, ReviewPolicy result
    expectedAkHex, vaultAddress, acc.threshold, acc.participants.size,
    requesterRole = roleFor(initiator), deviceFingerprint = IdentityDisplay.short(...),
)
val canApprove = decision.canApprove && extraReasons.isEmpty() && model.canApprove
render(ReviewScreen.build(this, model, onBack, onReject = { promptReject(ctx) },
    onApprove = { if (canApprove) approveSignerRequest(ctx, view) }, footnote = IRREVERSIBLE_WARNING))
```

- Everything on the screen comes from the PCZT decoded on this phone (`SignerTxViewData`) or
  from the stored vault; the request contributes only ids and the requester's slot.
- `SignerReviewMapping` can only add refusals (for example a vault threshold outside
  `2..participants`); it never removes one. `approveSignerRequest` re-runs `ReviewPolicy` and the
  intent-hash check before the share is used, as before.
- Refused: no Approve button; the reasons and every unknown output are listed in the red card.
- Warnings (high fee, missing sighash, recipient not in the output list) sit in a yellow card
  above the checks; they never block.
- Outputs are one line each (`payment · 1.2500 ZEC · 9c4e51…5642aa`); a line the mapping cannot
  parse is shown verbatim.
- Addresses are drawn whole. Line breaks fall only between 4-character groups of the middle,
  never inside the strong first and last 6. The drawn text carries zero-width break points, so
  it is not selectable; copying goes through explicit Copy actions that use the original string.

The sender's own review (`MainActivity.renderOwnReview`) uses the same screen and mapping
with `request = null`: "Built on this phone", the actions "Edit" and "Sign · 2 of 3" (all
shares here) or "Ask co-signers" (distributed), and a notice card that says who signs next.
Two sender-side refusals are added: the inspected sighash must equal the proposal's (the same
rule as `inspectedProposalOrRefuse`, which still runs before signing), and the inspected amount
must equal the amount that was typed.

The sender's payment progress is wired in `MainActivity.showProgress`. Local and distributed
signing, proving and broadcast render `ProgressScreen` instead of full-screen spinners and the
old "Ready to send" / "Sent" pages:

| Stage | Shown | Buttons |
|---|---|---|
| `WAITING_FOR_SIGNERS` | approvals "1 of 2 · waiting for 1 more" (distributed) | none; Back blocked |
| `SIGNING`, `PROVING` | FROST signature, then the Halo 2 proof | none; Back blocked |
| `READY` | signed and proved, txid card | Broadcast now (confirmation dialog, as before) · Not now |
| `BROADCASTING` | sending to lightwalletd; on failure the reason | Try again · Back to wallet |
| `SENT` | accepted, waiting for a block | View history · Back to wallet |
| any failure | the failed step in red with the reason ("nothing was signed/sent") | Back to review · Back to wallet |

While work runs, `busy(…, quiet = true)` blocks touches and Back without drawing over the
screen, and announces the step for TalkBack. The step in progress has a turning ring.
`SigningSteps.of(stage, approvals, threshold, builtBy, failedReason, minedHeight)` gives the
steps. Covered by `ScreenModelsTest` and `SignerReviewMappingTest`.

The Send form (`MainActivity.showSend`) starts the flow. It keeps the old checks and the same
`walletProposePczt` call, laid out as the design asks:

- "To" with a "Paste" action that also reads ZIP-321 payment links; under the field, the
  address kind from the Rust core in colour (unified and shielded in green, Sapling or
  transparent in yellow, invalid in red).
- "Amount" in Geist Mono at 30 sp with a "Max" action (spendable minus the 0.0001 ZEC fee
  estimate), then "Available · fee ≈" and the fiat value when a rate is set.
- "Memo" with a live UTF-8 byte counter against the 512-byte memo field.
- A muted card that says who signs next ("Needs 2 of 3 signatures. This phone signs once; …").
- "Review transaction" stays disabled while anything is missing, and the line above it says
  why: no address, not a testnet address, no amount, zero, memo too long, or more than the
  vault can spend (with the 10-confirmation hint when part of the balance is still confirming).
  A failing native call counts as an invalid address.
- Coming back from the review (Edit, Back, a failed build) refills the form with what was typed.

Receive and Invoice share three helpers in `MainActivity`: `qrTile` (the QR on a white tile with
a quiet zone, so it scans on the dark theme), `amountField` (the Geist Mono amount with its ZEC
unit, also used by Send) and `onEdit` (live checks on every keystroke).

- Receive: QR, the whole unified address with strong ends and an inline Copy, Share as the
  primary action, "Request an amount" (opens Invoice), a yellow testnet card and the raw Orchard
  receiver in a muted card.
- Invoice form: amount with live fiat, a note limited to 64 characters (the field stops there;
  before, longer notes were cut silently), "Create invoice" disabled until the amount is valid.
- Invoice: the amount in Geist Mono, an "Open · waiting for payment" or "Paid" chip, the note,
  the QR, the ZIP-321 link in mono with an inline Copy, and Share. The caption says how "paid"
  is decided: an incoming payment of at least the amount after the invoice was made. Opened
  from History, Back returns to History; right after creating one, Back returns to the form
  (system Back now matches the arrow).

Onboarding:

- Welcome: one sentence on what the vault is, a yellow "Zcash testnet" chip, "Open vault" as
  the only primary button when a vault exists, and the ways in as option rows (`optionRow`:
  title, one line, chevron) in two groups. "Set up across phones" comes first because it is
  the setup that gives a real threshold; "Set up on this phone" says it is for trying the app.
- Set up on this phone: the four steps in a card, then a yellow card that says what the vault
  will be able to do. Without the development option the other two shares are discarded, so the
  vault can receive but no one can sign from it; the old text said only "cannot sign alone".
  With the option, the card says this phone signs alone. "Set up across phones instead" sits
  under the primary button.
- Restore view-only: Paste, a multi-line mono field, a live "n / 192" counter, and the button
  disabled until the key is 192 hex characters (spaces and line breaks are ignored).

Distributed setup and co-signing use two more helpers: `segmented` (equal pills, one selected,
for the vault shape and the participant number) and `labelled` (a section label above a field,
with an optional inline action and caption).

- Set up across phones: vault shape (2 of 3 … 4 of 5) and "This phone is participant" as
  segmented rows; changing the shape keeps what was typed (before, it re-rendered the page and
  cleared relay and passphrase). Relay, room passphrase, a card on timing ("start all N phones
  within 3 minutes"), and "Start key ceremony" disabled until the relay and an 8-character
  passphrase are there. The legacy ceremony without a roster is folded under "Developer
  options" in a red card. The ceremony call, roster binding and sealing are unchanged.
- Co-sign a payment: relay, passphrase with an inline "Room id", and "Signs as" offering only
  this phone's shares that may sign (before, a spinner listed every participant and the wrong
  choice was refused afterwards). "Wait for a request" is disabled with the reason; a failed
  wait shows in a red card. The device identity sits in a muted card with a link to the roster.
- Password fields keep Geist: `input()` sets the typeface after the input type, which Android
  otherwise resets to monospace.

Lists use two helpers in `MainActivity`: `listRow` (icon in a circle or a mono number badge,
title, subtitle, a right-hand value in Geist Mono with an optional second line, chevron when the
row opens something) and `listGroup` (rows on one card, divided by hairlines). `iconCircle`
draws the 40dp circle.

- History: three groups, Pending, Transactions and Invoices. Each row has a direction icon,
  the counterparty or memo, the signed amount in mono (green for received) and the state under
  it; pull to refresh. Empty state: an icon, one sentence and Receive.
- Transaction: the signed amount at 36 sp, the fiat line, a state chip ("Confirmed · block …"),
  the memo, details in a card, and the transaction id in mono with an inline Copy.
- Settings: Vault rows (Participants, Signing, Roles and audit log, Device identities and
  roster), the server field with "Test and save", language and currency as segmented pills, a
  Security card, About rows (How the vault works, Diagnostics) and a danger zone with a red
  outlined "Delete the vault from this phone", which opens the red delete sheet.
- Participants: "2 of 3" in mono, one row per participant with its slot badge (filled for this
  phone) and role, then Shares (roster, import, export) and Keys.
- Roles and audit: a yellow card saying roles are application policy, participant rows that open
  the role sheet, and the local audit log with its chain check.
- Signing: how many signing shares this phone holds, "Co-sign a payment", a row to the roles,
  and the recent sessions parsed from the local signing log.
- Device identities: this phone's whole fingerprint in groups of four (it is compared out of
  band, so it is no longer cut), relay and room passphrase, "Adopt this phone into the roster",
  "Load roster", then the roster as a summary card and slot rows with badges. Adoption and the
  confirmation logic are unchanged.

Every dialog is a `FrostSheet` (`ui/FrostSheet.kt`). It keeps the `AlertDialog.Builder` calls
(`setTitle`, `setMessage`, `setView`, `setItems`, `setPositiveButton`, `setNeutralButton`,
`setNegativeButton`, `setCancelable`, `show`) and adds `setDestructiveButton`, so a call site
changes one word. It opens a bottom sheet, fully expanded: a handle, the title at 20 sp, the
message in secondary text, the custom view or the items as rows on a card, and full-width pill
buttons, the main one first. Destructive actions (Delete forever, Replace, Reject, Run legacy
DKG) use the red pill. Every button closes the sheet before its action runs.

- How the vault works is a page now, not a dialog: Shares, Review first, At rest, Roles and
  Network as short sections, then "Got it".
- The address sheet shows the whole address with strong ends, then Copy and Close.
- The signer's result pages use the review layout. Signed: a green check, "Your signature share
  was sent", the amount, the recipient and the details, then Done and History. Refused before
  review (the PCZT could not be decoded): a red card "This phone will not sign" with the reason
  in mono, the request details, then "Reject request" and Back. The sender's equivalent
  (`renderOwnReviewUnavailable`) uses the same card.
- The busy overlay dims the screen and shows one card with a spinner and the step in words.
- Short notices ("Copied · clears in 60 s", "Roster confirmed") are a raised pill above the tab
  bar that fades in and out (`toast()` in `MainActivity`); the platform toast, which cannot be
  styled, is no longer used. TalkBack reads the notice aloud.
- Diagnostics (`DiagnosticsActivity`, `res/layout/activity_main.xml`) uses the tokens too: the
  title, a muted status card that turns green or red, one primary and two secondary pills, and
  the output in mono on a card. Fonts are set in code there, because `android:fontFamily` with
  a font resource is ignored before API 26 and minSdk is 24.

## Screens as rendered

Rendered with Robolectric 4.12 native graphics (Android 14, 390×844 dp, xxhdpi) from the real
`MainActivity` and screen builders with a seeded test vault, not captured on a phone.

| Home | Send | Send, blocked | Sender's review |
|---|---|---|---|
| ![Home](screenshots/home.png) | ![Send](screenshots/send.png) | ![Blocked](screenshots/send-blocked.png) | ![Own](screenshots/review-own.png) |

| Signer's review | Signer, refused | Waiting for signers | Ready to broadcast |
|---|---|---|---|
| ![Review](screenshots/review.png) | ![Refused](screenshots/review-refused.png) | ![Waiting](screenshots/progress-waiting.png) | ![Ready](screenshots/progress.png) |

| Receive | Invoice | Welcome | Set up on this phone |
|---|---|---|---|
| ![Receive](screenshots/receive.png) | ![Invoice](screenshots/invoice.png) | ![Welcome](screenshots/welcome.png) | ![Create](screenshots/create.png) |

| Restore view-only | Set up across phones | Co-sign a payment | Signed |
|---|---|---|---|
| ![Restore](screenshots/restore.png) | ![Distributed](screenshots/distributed.png) | ![Co-sign](screenshots/cosign.png) | ![Signed](screenshots/signer-done.png) |

| History | No history yet | Transaction | Settings |
|---|---|---|---|
| ![History](screenshots/history.png) | ![Empty](screenshots/history-empty.png) | ![Transaction](screenshots/tx-detail.png) | ![Settings](screenshots/settings.png) |

| Participants | Roles and audit | Signing | Device identities |
|---|---|---|---|
| ![Participants](screenshots/participants.png) | ![Roles](screenshots/roles.png) | ![Signing](screenshots/signing.png) | ![Roster](screenshots/roster.png) |

| Delete sheet | Export sheet | Role sheet | Address sheet |
|---|---|---|---|
| ![Delete](screenshots/sheet-delete.png) | ![Export](screenshots/sheet-export.png) | ![Role](screenshots/sheet-role.png) | ![Address](screenshots/sheet-address.png) |

| Signer, cannot decode | Sender, cannot decode | How the vault works | Working |
|---|---|---|---|
| ![Signer failed](screenshots/signer-failed.png) | ![Sender failed](screenshots/review-unavailable.png) | ![How](screenshots/how.png) | ![Busy](screenshots/busy.png) |

| Settings, lower half | Notice | Diagnostics |
|---|---|---|
| ![Settings, lower half](screenshots/settings-more.png) | ![Notice](screenshots/notice.png) | ![Diagnostics](screenshots/diagnostics.png) |

Light theme (Settings → Appearance → Light), same code and data:

| Home | Send | Sender's review | Receive |
|---|---|---|---|
| ![Home, light](screenshots/light-home.png) | ![Send, light](screenshots/light-send.png) | ![Review, light](screenshots/light-review.png) | ![Receive, light](screenshots/light-receive.png) |

| Settings | Delete sheet |
|---|---|
| ![Settings, light](screenshots/light-settings.png) | ![Delete sheet, light](screenshots/light-sheet-delete.png) |

Sheets are drawn over the screen they open from with the dim scrim, as on a phone. The busy
spinner does not animate under Robolectric, so that card shows only its text.

## On an emulator

The debug APK with the Rust core built for x86_64 (`cargo ndk`, see `android/build_native.sh`),
on an Android 11 emulator (Pixel 5 profile, 1080×2340, software rendering). The vault was made
with "Set up on this phone" and sealed behind the device lock (PIN prompt drawn by Android).
Diagnostics ran a 2-of-3 DKG and a RedPallas threshold signature in the Rust core on the device:
`RESULT: PASS`.

First without a server: the balance shows a dash, the address waits for the first sync and
Sync fails with a plain sentence.

| Welcome | Home | Receive, no address yet | Sync failed |
|---|---|---|---|
| ![Welcome](screenshots/device-welcome.png) | ![Home](screenshots/device-home.png) | ![Receive](screenshots/device-receive-pending.png) | ![Sync failed](screenshots/device-sheet-sync.png) |

| History | Settings, lower half | Delete sheet | Diagnostics |
|---|---|---|---|
| ![History](screenshots/device-history.png) | ![Settings](screenshots/device-settings.png) | ![Delete](screenshots/device-sheet-delete.png) | ![Diagnostics](screenshots/device-diagnostics.png) |

| Home, light | Send, light | Receive, light | Settings, light |
|---|---|---|---|
| ![Home, light](screenshots/device-light-home.png) | ![Send, light](screenshots/device-light-send.png) | ![Receive, light](screenshots/device-light-receive.png) | ![Settings, light](screenshots/device-light-settings.png) |

Then synced with testnet lightwalletd (`testnet.zec.rocks`, reached from the emulator through a
local gRPC bridge set as the server in Settings, chain tip 4 764 799): the vault's own address,
a zero balance with the synced block line, a QR on Receive, a ZIP-321 invoice and the invoice in
History.

| Home, synced | Receive | Invoice | History |
|---|---|---|---|
| ![Home, synced](screenshots/device-synced-home.png) | ![Receive](screenshots/device-synced-receive.png) | ![Invoice](screenshots/device-invoice.png) | ![History](screenshots/device-history-invoice.png) |

And set up across phones: the emulator as participant 01, participants 02 and 03 run by the same
Rust core on the host, all through a local `zkf-relay`. The roster-bound key ceremony finished
with one group key on all three, the share was sealed behind the device lock, and the roster on
the phone lists the host participants' identities.

| Set up across phones | Home, distributed | Participants | Roster |
|---|---|---|---|
| ![Set up across phones](screenshots/device-distributed.png) | ![Home, distributed](screenshots/device-distributed-home.png) | ![Participants](screenshots/device-participants.png) | ![Roster](screenshots/device-roster.png) |

| Send, synced | Signing | Co-sign, waiting |
|---|---|---|
| ![Send](screenshots/device-send-synced.png) | ![Signing](screenshots/device-signing.png) | ![Co-sign](screenshots/device-cosign-waiting.png) |

Then a payment signed between phones. Participant 02 on the host built a PCZT with the wallet's
transaction builder that spends a note of the vault (0.25 ZEC with a memo to a new address,
change back to the vault) and started a session through the relay; the emulator, waiting in
Co-sign, received it, decoded it and showed the review. Approve and sign asked for the device
lock, the emulator sent its signature share, and participant 02 combined a 2-of-3 RedPallas
signature that verifies under the spend's `rk`. A second request was rejected on the emulator,
and participant 02 stopped with "slot 1 rejected this signing request". The note is made up (a
new testnet vault has no funds and no faucet is reachable from here), so the transaction was
not broadcast; the screens and the protocol are the real ones.

| Review | Review, outputs and details | Reject | Signed |
|---|---|---|---|
| ![Review](screenshots/device-cosign-review.png) | ![Review details](screenshots/device-cosign-review-details.png) | ![Reject](screenshots/device-cosign-reject.png) | ![Signed](screenshots/device-cosign-signed.png) |

Then the sender's side. A PCZT built on the host over a made-up vault note was handed to the
app's own review through a scratch instrumentation test (the vault has no testnet funds). The
emulator showed the review, asked the co-signer through the relay, combined the 2-of-3
signature, built the Halo 2 proof on the phone (about 30 s) and broadcast. Testnet refused the
transaction (it spends a note that is not on chain and was built for an older upgrade), and the
progress shows that refusal in plain words.

| Sender's review | Waiting for co-signers | Ready to broadcast | Refused by the network |
|---|---|---|---|
| ![Sender review](screenshots/device-sender-review.png) | ![Waiting](screenshots/device-sender-waiting.png) | ![Ready](screenshots/device-sender-ready.png) | ![Refused](screenshots/device-sender-rejected.png) |

Open: while it waits for co-signers, the progress is covered by a grey layer (visible in the
second shot); the proving and later steps are not. Not yet fixed.

Fonts, sizes, spacing and colours match the Robolectric renders. What only the device showed,
now fixed:

- Every prompt that unlocks the sealing key failed: it offered Class 2 (weak) biometrics with a
  Keystore key, which Android rejects ("Crypto-based authentication is not supported for
  Class 2 (Weak) biometrics"), so a new vault could only be kept under the legacy seal. Such
  prompts now ask for strong biometrics or the device credential, as the key does
  (`BiometricGate.authenticatorsFor`, with a test).
- The tab bar's shadow was clipped to its container's padding and showed as square grey
  corners under the pill on the light theme. The container no longer clips it, and the
  elevation is 3 dp so the whole shadow fits.
- A vault made offline has no unified address until its first sync. Home, Receive and Invoice
  showed an empty space, and Copy and Share handed out an empty string. They now say that the
  address comes with the first sync and offer Sync now.
- The manual Sync sheet showed the raw "transport error". It now uses the same plain sentences
  as every other error sheet.
- After switching between dark and light, Settings came back scrolled to the top. It keeps its
  place now.
- A manual sync that worked kept the "Sync error" line of an earlier failed attempt.
- "Set up across phones" always answered "Roster-bound DKG unavailable", and roster adoption and
  every PCZT signing call were refused the same way: the bridge looked the generated functions
  up by name, and Kotlin mangles the JVM name of a function with unsigned parameters
  (`dkgRunAuthenticatedBootstrap-d8ESq_o`). Fixed in `SecurityBridge`, with a test that looks
  every roster-bound call up in the compiled bindings.
- In the Rust core the roster exchange waited for a hello from the phone itself, which never
  comes, so every ceremony ran to its full timeout (3 minutes in the app) and phones started
  with different timeouts fell out of step. It now ends when the other phones have answered
  (`collect_roster_hellos`; the bootstrap test went from 41 s to 2 s and now checks it).
- No payment could be signed between phones. The review read each output back with the PCZT's
  `ock` as if it were an outgoing viewing key, and the wallet's builder leaves no `ock` at all,
  so every output was "encrypted under an unknown outgoing viewing key" and the phone that built
  the payment refused to start. The core now recovers outputs with the vault's own OVKs (both
  phones derive the viewing key from their share), and counts change to the vault's internal
  address as change (`inspect_pczt_for_vault`, tested on PCZTs from the builder).
- The phone that started a session stopped at once with "envelope claims an invalid sender
  slot": the relay echoes a device's own commitment back to it, and the authenticated signing
  loops did not skip it (the older loops did). There was no test of a whole signing session;
  `tests/distributed_signing.rs` now runs one over a relay and fails without the fix.
- The phone's review listed outputs as raw text (`valueZat-s-VKNKU=124990000`), counted the
  change as unknown and showed the empty memo as "�": Kotlin mangles the getters of unsigned
  fields and the bridge kept the mangled name, and a ZIP 302 "no memo" was decoded as text.

The Send shots ran the address and amount checks through the real Rust core
(`libfrost_core_prototype.so` built for the host with `--features wallet`, loaded through JNA).

## Porting status

- Done: tokens, fonts (Geist, Geist Mono; Manrope removed), drawables and theme in `res/`.
  No colour is hard-coded in Kotlin or in a drawable, apart from the white QR tile, which must
  stay white to scan. All-caps micro labels became sentence case, and no text is smaller than
  12 sp (the tab bar labels included). Every screen in the app follows the design: Home, Send,
  both reviews and the progress, Receive and Invoice, onboarding (Welcome, Set up on this
  phone, Restore view-only, Set up across phones), Co-sign a payment and the signer's results,
  History and the transaction, Settings, Participants, Roles and audit, Signing, Device
  identities, How the vault works, the busy overlay and Diagnostics. Every dialog is a
  `FrostSheet` and every notice a pill. Dark and light themes both work, chosen in Settings.
  The old `card`, `chip`, `kv` and `dangerButton` helpers are gone, and so is the legacy blind
  signer, which had no entry point in the app.
- Checked: `gradle assembleDebug testDebugUnitTest lintDebug` (Gradle 8.7, AGP 8.5.2, SDK 34):
  build successful, 112 unit tests, lint 0 errors. Robolectric renders of every screen in the
  dark theme and of the main screens in the light theme. The APK with the Rust core on an
  Android 11 emulator, both themes (see "On an emulator").
- Outside the app's reach: the device-lock prompt (BiometricPrompt and the device credential
  screen) is drawn by Android. The app keeps it on purpose: the Keystore key that seals the
  shares only opens after that system check, and an in-app PIN pad would be weaker.
- Not checked: a real phone (fingerprint or face unlock, a real GPU, gestures). A payment
  signed between phones was run on the emulator from both sides (see "On an emulator").
