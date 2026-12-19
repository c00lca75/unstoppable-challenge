package io.frostun.wallet

/**
 * The intent the user explicitly approved on the review screen.
 *
 * This is kept in process memory only: a restart (or [ApprovalState.clear])
 * invalidates it, and it is valid for a single commit.
 */
data class ApprovedIntent(
    val intentHashHex: String,
    val recipient: String,
    val amountZat: Long,
    val feeZat: Long,
    val approvedAtMillis: Long,
)

/**
 * Pure approval state machine.
 *
 * The commit call must present exactly the intent/recipient/amount/fee that the
 * user approved. Any difference burns the approval and the commit is refused.
 */
class ApprovalState(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var approved: ApprovedIntent? = null

    fun remember(
        intentHashHex: String,
        recipient: String,
        amountZat: Long,
        feeZat: Long,
    ): ApprovedIntent {
        val intent = ApprovedIntent(
            intentHashHex = intentHashHex.trim().lowercase(),
            recipient = recipient.trim(),
            amountZat = amountZat,
            feeZat = feeZat,
            approvedAtMillis = clock(),
        )
        approved = intent
        return intent
    }

    /** Current approval, or null when absent/expired. Expired state is cleared. */
    fun current(): ApprovedIntent? {
        val intent = approved ?: return null
        if (clock() - intent.approvedAtMillis > ttlMillis) {
            approved = null
            return null
        }
        return intent
    }

    /**
     * Consume the approval for one commit. Returns true only when every reviewed
     * field is unchanged. The approval is burned in all cases (single use).
     */
    fun consume(
        intentHashHex: String,
        recipient: String,
        amountZat: Long,
        feeZat: Long,
    ): Boolean {
        val intent = current() ?: return false
        approved = null
        val matches = intent.intentHashHex == intentHashHex.trim().lowercase() &&
            intent.recipient == recipient.trim() &&
            intent.amountZat == amountZat &&
            intent.feeZat == feeZat
        return matches
    }

    fun clear() {
        approved = null
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 5 * 60 * 1000L
    }
}

/**
 * Process-wide, memory-only approval slot used by the signer screen.
 * It intentionally has no persistence.
 */
object SigningApprovals {
    val state: ApprovalState = ApprovalState()
}
