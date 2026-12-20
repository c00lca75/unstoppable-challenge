package io.frostun.wallet

/**
 * Kotlin mirror of the Rust `SignerTxView` record returned by
 * `inspectPcztForSigner`. Field names match the FFI contract exactly.
 *
 * `outputs` / `unknownOutputs` are display strings rendered by
 * [SecurityBridge]; `unknownOutputs` is the important one: a non-empty list
 * blocks approval.
 */
data class SignerTxViewData(
    val intentHashHex: String = "",
    val sighashHex: String = "",
    val network: String = "",
    val vaultAkHex: String = "",
    val recipient: String = "",
    val amountZat: Long = 0L,
    val feeZat: Long = 0L,
    val memo: String = "",
    val outputs: List<String> = emptyList(),
    val unknownOutputs: List<String> = emptyList(),
    val spends: Int = 0,
)

/**
 * Kotlin mirror of the Rust `SignRequestView` record returned by
 * `distributedSignPeek`. The PCZT is inspected locally before any approval.
 */
class SignRequestData(
    val requestId: String = "",
    val pczt: ByteArray = ByteArray(0),
    val intentHashHex: String = "",
    val initiator: Int = 0,
    val threshold: Int = 0,
    val sessionId: String = "",
    val vaultAkHex: String = "",
)

/**
 * Result of the local review policy.
 *
 * [reasons] is non-empty exactly when approval must be refused; [warnings]
 * are always shown above the Approve button.
 */
data class ReviewDecision(
    val canApprove: Boolean,
    val reasons: List<String>,
    val warnings: List<String>,
    val changeDetected: Boolean,
    val recipientListedInOutputs: Boolean,
    val intentMatchesRequest: Boolean,
)

/**
 * Pure review policy for a signer-visible transaction. No Android imports.
 *
 * The rules are deliberately conservative: anything the inspector could not
 * classify, any vault-key mismatch, and any non-testnet network is refused.
 */
object ReviewPolicy {
    const val IRREVERSIBLE_WARNING =
        "Check the recipient, amount and fee. A FROST signature is irreversible: " +
            "once the transaction is broadcast it cannot be recalled or refunded."

    /** 0.01 ZEC — a fee above this is surfaced as suspicious (not blocked). */
    const val SUSPICIOUS_FEE_ZAT: Long = 1_000_000L

    fun evaluate(
        view: SignerTxViewData,
        expectedAkHex: String,
        vaultAddress: String,
        requestIntentHashHex: String? = null,
    ): ReviewDecision {
        val reasons = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val intent = view.intentHashHex.trim()
        if (!isHex(intent, 64)) {
            reasons += "The request does not carry a valid 32-byte intent hash, so nothing can be approved safely."
        }

        val ak = view.vaultAkHex.trim().lowercase()
        val expected = expectedAkHex.trim().lowercase()
        if (ak.isEmpty()) {
            reasons += "The request does not name the vault key (ak)."
        } else if (expected.isNotEmpty() && ak != expected) {
            reasons += "This request targets a different vault key than the one on this device."
        }

        val network = view.network.trim().lowercase()
        when {
            network.isEmpty() -> reasons += "The network was not reported by the inspector."
            network.contains("main") -> reasons += "This build is testnet-only; a mainnet transaction cannot be signed."
        }

        if (view.recipient.isBlank()) {
            reasons += "No recipient could be parsed from the transaction."
        }
        if (view.amountZat <= 0L) {
            reasons += "The parsed amount is zero or negative."
        }
        if (view.feeZat < 0L) {
            reasons += "The parsed fee is negative."
        }
        if (view.unknownOutputs.isNotEmpty()) {
            reasons += "The transaction contains ${view.unknownOutputs.size} output(s) that this wallet " +
                "cannot classify. Refusing to sign unknown outputs."
        }
        if (view.outputs.isEmpty() && view.unknownOutputs.isEmpty()) {
            warnings += "The inspector did not provide an output breakdown."
        }

        if (view.feeZat > SUSPICIOUS_FEE_ZAT || (view.amountZat > 0L && view.feeZat > view.amountZat)) {
            warnings += "The fee is unusually high relative to the amount."
        }
        if (!isHex(view.sighashHex.trim(), 64)) {
            warnings += "The sighash was not reported; the signer cannot cross-check it against the PCZT."
        }
        if (view.spends > 64) {
            warnings += "The transaction spends ${view.spends} notes; this is unusual."
        }

        val changeDetected = vaultAddress.isNotBlank() &&
            view.recipient != vaultAddress &&
            view.outputs.any { io.frostun.wallet.ui.SignerReviewMapping.isChange(it, vaultAddress) }

        val recipientListed = view.outputs.isEmpty() ||
            view.outputs.any { it.contains(view.recipient, ignoreCase = true) }
        if (!recipientListed) {
            warnings += "The primary recipient does not appear in the output list as displayed."
        }

        val intentMatches = requestIntentHashHex == null ||
            requestIntentHashHex.trim().lowercase() == intent
        if (!intentMatches) {
            reasons += "The inspected intent hash does not match the request; the package changed after review."
        }

        if (view.memo.isNotBlank() && view.memo.length > 200) {
            warnings += "The memo is unusually long."
        }

        warnings += IRREVERSIBLE_WARNING
        return ReviewDecision(
            canApprove = reasons.isEmpty(),
            reasons = reasons,
            warnings = warnings,
            changeDetected = changeDetected,
            recipientListedInOutputs = recipientListed,
            intentMatchesRequest = intentMatches,
        )
    }

    fun isHex(value: String, length: Int): Boolean =
        value.length == length && value.all { it in "0123456789abcdefABCDEF" }

    fun shortHex(value: String, head: Int = 10, tail: Int = 6): String =
        if (value.length <= head + tail + 1) value else "${value.take(head)}…${value.takeLast(tail)}"

    fun zec(zat: Long): String {
        val negative = zat < 0
        val abs = kotlin.math.abs(zat)
        val text = String.format(java.util.Locale.US, "%.8f", abs / 1e8)
            .trimEnd('0')
            .trimEnd('.')
        return (if (negative) "-" else "") + text + " ZEC"
    }
}
