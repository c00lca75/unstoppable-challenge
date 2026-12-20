package io.frostun.wallet.ui

import io.frostun.wallet.ReviewDecision
import io.frostun.wallet.ReviewPolicy
import io.frostun.wallet.SignRequestData
import io.frostun.wallet.SignerTxViewData

/**
 * Turns what this phone inspected into the review screen's model.
 *
 * Pure Kotlin, no Android types. Everything shown comes from [SignerTxViewData]
 * (the PCZT decoded on this phone) or from the vault stored here; the request
 * contributes only ids and the requester's slot. The approval rule itself stays
 * in [ReviewPolicy] and in MainActivity's re-check before the share is used:
 * this mapping can only add refusals, never remove one.
 */
object SignerReviewMapping {

    /**
     * [request] is null for a payment built on this phone; then
     * [proposalSighashHex] must be the proposal's sighash, and a mismatch with
     * the inspected one is a refusal (the same rule as the signing gate).
     */
    fun model(
        view: SignerTxViewData,
        request: SignRequestData?,
        decision: ReviewDecision,
        extraRefusals: List<String>,
        expectedAkHex: String,
        vaultAddress: String,
        threshold: Int,
        participants: Int,
        requesterRole: String?,
        deviceFingerprint: String?,
        proposalSighashHex: String? = null,
    ): ReviewModel {
        val sighashMatchesProposal = proposalSighashHex != null && view.sighashHex.isNotBlank() &&
            view.sighashHex.equals(proposalSighashHex, ignoreCase = true)
        val selfSend = vaultAddress.isNotBlank() && view.recipient.equals(vaultAddress, ignoreCase = true)
        val change = if (vaultAddress.isBlank() || selfSend) emptyList()
        else view.outputs.filter { isChange(it, vaultAddress) }
        // Zero-value outputs are Orchard padding, not payments.
        val payments = (view.outputs - change.toSet()).filter { valueOf(it) != 0L }
        val changeValues = change.map { valueOf(it) }
        val changeZat = if (changeValues.any { it == null }) null else changeValues.sumOf { it ?: 0L }

        val refusals = decision.reasons + extraRefusals +
            (if (threshold < 2 || threshold > participants) {
                listOf("This vault's threshold ($threshold of $participants) is not one this phone can sign for.")
            } else {
                emptyList()
            }) +
            (if (request == null && !sighashMatchesProposal) {
                listOf("The inspected sighash does not match the proposal.")
            } else {
                emptyList()
            })
        val checks = mutableListOf<String>()
        if (refusals.isEmpty()) {
            if (expectedAkHex.isNotBlank()) checks += "Spends only from this vault's key"
            checks += "Built for ${view.network.ifBlank { "an unreported network" }}"
            if (view.outputs.isNotEmpty() && view.unknownOutputs.isEmpty()) checks += "Every output decoded on this phone"
            if (request != null && decision.intentMatchesRequest && request.intentHashHex.isNotBlank()) checks += "Intent hash matches the request"
            if (request == null && sighashMatchesProposal) checks += "Signed message equals this proposal"
            if (decision.changeDetected) checks += "Change returns to this vault's address"
            checks += "Amount and fee computed here from the transaction"
        }

        val requester = when {
            request == null -> null
            request.initiator > 0 -> "participant %02d".format(request.initiator) + (requesterRole?.let { " \u00b7 $it" } ?: "")
            else -> "an unnamed participant"
        }

        val technical = buildList {
            if (request != null) add("Request" to ReviewPolicy.shortHex(request.requestId))
            if (request != null && request.sessionId.isNotBlank()) add("Session" to ReviewPolicy.shortHex(request.sessionId))
            add("Vault key (ak)" to ReviewPolicy.shortHex(view.vaultAkHex.ifBlank { "not reported" }))
            add("Intent" to ReviewPolicy.shortHex(view.intentHashHex.ifBlank { "not reported" }))
            add("Sighash" to ReviewPolicy.shortHex(view.sighashHex.ifBlank { "not reported" }))
            if (request != null && request.threshold > 0) add("Request threshold" to request.threshold.toString())
            deviceFingerprint?.let { add("This device" to it) }
        }

        return ReviewModel(
            requester = requester,
            requesterFingerprint = null,
            amountZat = view.amountZat,
            recipient = view.recipient,
            recipientKind = recipientKind(view.recipient),
            memo = view.memo.ifBlank { null },
            network = view.network.ifBlank { "not reported" },
            feeZat = view.feeZat,
            changeZat = changeZat,
            spendCount = view.spends,
            pool = poolsOf(view.outputs),
            paymentOutputs = payments.size,
            changeOutputs = change.size,
            checks = checks,
            intentHashHex = view.intentHashHex,
            threshold = threshold,
            participants = participants,
            refusals = refusals,
            warnings = decision.warnings.filter { it != ReviewPolicy.IRREVERSIBLE_WARNING },
            outputs = view.outputs.map { describeOutput(it, vaultAddress, selfSend) },
            unknownOutputs = view.unknownOutputs,
            technical = technical,
        )
    }

    /** `valueZat=…` from an inspector output line; null when it is not there. */
    /**
     * Change is an output to the vault's own address, or one the core marked as
     * change (the vault's internal change address, known from its viewing key).
     */
    fun isChange(output: String, vaultAddress: String): Boolean =
        Regex("""\bisChange=true\b""").containsMatchIn(output) ||
            (vaultAddress.isNotBlank() && output.contains(vaultAddress, ignoreCase = true))

    fun valueOf(output: String): Long? =
        Regex("""\bvalueZat=(\d+)""").find(output)?.groupValues?.get(1)?.toLongOrNull()

    /**
     * One readable line for an inspector output: role, exact value, receiver
     * ends (the pool is in the details card). Falls back to the raw text when it cannot be parsed, so
     * nothing the inspector reported is ever hidden.
     */
    fun describeOutput(raw: String, vaultAddress: String, selfSend: Boolean): String {
        val receiver = Regex("""\brecipientHex=([0-9a-fA-F]+)""").find(raw)?.groupValues?.get(1)
        val value = valueOf(raw)
        if (receiver == null || value == null) return raw
        val role = when {
            value == 0L -> "padding"
            !selfSend && isChange(raw, vaultAddress) -> "change"
            else -> "payment"
        }
        return listOf(role, FrostFormat.zec(value) + " ZEC", FrostFormat.shortAddress(receiver))
            .joinToString(" \u00b7 ")
    }

    /** Distinct pools named in the outputs, e.g. "Orchard"; "shielded" when none is named. */
    fun poolsOf(outputs: List<String>): String {
        val pools = outputs.mapNotNull { Regex("""\bpool=(\w+)""").find(it)?.groupValues?.get(1) }
            .map { p -> p.lowercase().replaceFirstChar { it.uppercaseChar() } }
            .distinct()
        return if (pools.isEmpty()) "shielded" else pools.joinToString(" + ")
    }

    fun recipientKind(recipient: String): String {
        val r = recipient.trim()
        return when {
            r.isEmpty() -> "not reported"
            r.length == 86 && ReviewPolicy.isHex(r, 86) -> "Orchard receiver"
            r.startsWith("utest") || r.startsWith("u1") -> "Unified address"
            else -> "address"
        }
    }
}
