package io.frostun.wallet

/** Plain sentences for errors that come back from lightwalletd. Pure, for JVM tests. */
object NetworkErrors {
    private const val REJECTED = "lightwalletd rejected the transaction"

    /**
     * The node's own reason, without the transaction id, the error code and the
     * "failed to validate" wrapping; null when [raw] is not a rejected broadcast.
     */
    fun broadcastRejected(raw: String): String? {
        if (!raw.contains(REJECTED)) return null
        val reason = raw.substringAfterLast("error:", raw.substringAfter(REJECTED))
            .removePrefix(":")
            .replace(Regex("""\s*\(-?\d+\)\s*$"""), "")
            .substringAfterLast("validation:")
            .trim()
        val hint = when {
            reason.contains("consensus branch id") ->
                " It was built for another network upgrade; build the payment again after a sync."
            reason.contains("already", ignoreCase = true) -> " The network may already have it; check History."
            reason.contains("anchor", ignoreCase = true) || reason.contains("nullifier", ignoreCase = true) ->
                " Sync and build the payment again."
            else -> ""
        }
        val said = if (reason.isEmpty()) "" else " The node said: ${reason.trimEnd('.')}."
        return "The network refused this transaction, so nothing was spent.$said$hint"
    }
}
