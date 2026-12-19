package io.frostun.wallet.ui

/**
 * Plain data for the redesigned screens. No Android types: the app maps its
 * own records (SignerTxViewData, the signing session, …) into these, and the
 * rules below are covered by JVM tests.
 */

/** What the signer sees before approving. Built from the locally inspected PCZT, never from the request. */
data class ReviewModel(
    /** Who asked, e.g. "Participant 01 · Director"; null when this phone built the payment. */
    val requester: String?,
    /** Requester's device fingerprint, hex; grouped for display. */
    val requesterFingerprint: String?,
    val amountZat: Long,
    /** Full recipient (address or raw receiver hex); drawn whole with strong ends. */
    val recipient: String,
    /** "Orchard receiver", "Unified address", … */
    val recipientKind: String,
    /** Decrypted memo; null when there is none. */
    val memo: String?,
    val network: String,
    val feeZat: Long,
    /** Value going back to the vault; null when the inspector did not report it. */
    val changeZat: Long?,
    val spendCount: Int,
    val pool: String,
    val paymentOutputs: Int,
    val changeOutputs: Int,
    /** What this phone verified, one line each. Shown only when nothing is refused. */
    val checks: List<String>,
    val intentHashHex: String,
    /** Signatures needed, and how many participants the vault has. */
    val threshold: Int,
    val participants: Int,
    /** Reasons this phone refuses to sign (unknown output, mainnet, mismatch…). Non-empty = no Approve. */
    val refusals: List<String> = emptyList(),
    /** Shown above the buttons; they never block approval. */
    val warnings: List<String> = emptyList(),
    /** One line per output, e.g. "payment · 1.2500 ZEC · Orchard · 9c4e51…5642aa". */
    val outputs: List<String> = emptyList(),
    /** Outputs the inspector could not classify, verbatim; shown inside the refusal. */
    val unknownOutputs: List<String> = emptyList(),
    /** Request id, session, keys: label to value, for the "Technical details" card. */
    val technical: List<Pair<String, String>> = emptyList(),
) {
    val canApprove: Boolean
        get() = refusals.isEmpty() && amountZat > 0 && recipient.isNotBlank() &&
            intentHashHex.isNotBlank() && threshold >= 2 && threshold <= participants

    val signatureLabel: String get() = "$threshold of $participants"

    val outputsLabel: String
        get() {
            if (paymentOutputs == 0 && changeOutputs == 0) return "not reported"
            val pay = if (paymentOutputs == 1) "1 payment" else "$paymentOutputs payments"
            return when (changeOutputs) {
                0 -> pay
                1 -> "$pay + 1 change"
                else -> "$pay + $changeOutputs change"
            }
        }

    val spendsLabel: String get() = if (spendCount == 1) "1 note" else "$spendCount notes"

    /** What leaves the vault: amount plus fee. */
    val totalLabel: String get() = FrostFormat.zec(amountZat + feeZat) + " ZEC"

    val changeLabel: String
        get() = when {
            changeOutputs == 0 -> "none"
            changeZat == null -> "to the vault address"
            else -> FrostFormat.zec(changeZat) + " ZEC"
        }

    /** Short intent hash for the footer: first and last 8 hex digits, grouped. */
    val intentShort: String
        get() {
            val h = intentHashHex.filter { it.isLetterOrDigit() }.lowercase()
            return if (h.length <= 16) FrostFormat.groupHex(h).lowercase()
            else FrostFormat.groupHex(h.take(8)).lowercase() + " \u2026 " + FrostFormat.groupHex(h.takeLast(8)).lowercase()
        }
}

/**
 * The life of one payment after it was reviewed. [READY]: signed and proved,
 * waiting for the person to broadcast. [SENT]: accepted by lightwalletd, not
 * yet seen in a block.
 */
enum class SigningStage { WAITING_FOR_SIGNERS, SIGNING, PROVING, READY, BROADCASTING, SENT, MINED }

enum class StepState { DONE, CURRENT, PENDING, FAILED }

data class ProgressStep(val title: String, val detail: String, val state: StepState)

object SigningSteps {
    /**
     * Steps for the progress screen. [approvals] is how many signers approved
     * so far (this phone included), [threshold] how many are needed. When
     * [failedReason] is set, the step of [stage] failed and shows the reason.
     */
    fun of(
        stage: SigningStage,
        approvals: Int,
        threshold: Int,
        builtBy: String,
        failedReason: String? = null,
        minedHeight: Long? = null,
    ): List<ProgressStep> {
        require(threshold >= 1) { "threshold must be positive" }
        val missing = (threshold - approvals).coerceAtLeast(0)
        val at = when (stage) {
            SigningStage.WAITING_FOR_SIGNERS -> 1
            SigningStage.SIGNING -> 2
            SigningStage.PROVING -> 3
            SigningStage.READY, SigningStage.BROADCASTING -> 4
            SigningStage.SENT, SigningStage.MINED -> 5
        }
        val defs = listOf(
            "Built and reviewed" to builtBy,
            (if (missing == 0) "Approved by $threshold of $threshold" else "Approvals") to
                (if (missing > 0) "$approvals of $threshold \u00b7 waiting for $missing more" else "threshold reached"),
            "Signature combined" to "FROST \u00b7 $threshold shares",
            "Proof created" to "Halo 2 \u00b7 on this phone",
            "Sent to the network" to (if (stage == SigningStage.READY) "ready \u00b7 waiting for you" else "lightwalletd"),
            "Mined" to (minedHeight?.let { "block $it" } ?: "usually 1\u20133 minutes"),
        )
        val mined = stage == SigningStage.MINED && failedReason == null
        return defs.mapIndexed { i, (title, detail) ->
            when {
                mined || i < at -> ProgressStep(title, detail, StepState.DONE)
                i == at && failedReason != null -> ProgressStep(title, failedReason, StepState.FAILED)
                i == at -> ProgressStep(title, detail, StepState.CURRENT)
                else -> ProgressStep(title, detail, StepState.PENDING)
            }
        }
    }
}
