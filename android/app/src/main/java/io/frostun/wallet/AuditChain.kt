package io.frostun.wallet

import java.security.MessageDigest

/**
 * One append-only local audit event.
 *
 * [hash] chains the event to [prevHash], so removing/reordering/editing a
 * middle entry is detectable when the chain is verified. This log is local to
 * the device; it is not anchored on-chain and is not a consensus record.
 */
data class AuditRecord(
    val seq: Long,
    val timestampMillis: Long,
    val actor: String,
    val action: String,
    val before: String,
    val after: String,
    val prevHash: String,
    val hash: String,
)

/**
 * Pure hash-chain ledger used by [AuditLog]. No Android imports.
 */
object AuditChain {
    val GENESIS: String = "0".repeat(64)

    fun canonical(
        seq: Long,
        timestampMillis: Long,
        actor: String,
        action: String,
        before: String,
        after: String,
        prevHash: String,
    ): String = listOf(
        seq.toString(),
        timestampMillis.toString(),
        field(actor),
        field(action),
        field(before),
        field(after),
        prevHash,
    ).joinToString("|")

    fun hashOf(
        seq: Long,
        timestampMillis: Long,
        actor: String,
        action: String,
        before: String,
        after: String,
        prevHash: String,
    ): String = sha256Hex(
        canonical(seq, timestampMillis, actor, action, before, after, prevHash),
    )

    fun append(
        records: List<AuditRecord>,
        actor: String,
        action: String,
        before: String,
        after: String,
        timestampMillis: Long,
    ): AuditRecord {
        val seq = (records.lastOrNull()?.seq ?: 0L) + 1L
        val prev = records.lastOrNull()?.hash ?: GENESIS
        return AuditRecord(
            seq = seq,
            timestampMillis = timestampMillis,
            actor = actor,
            action = action,
            before = before,
            after = after,
            prevHash = prev,
            hash = hashOf(seq, timestampMillis, actor, action, before, after, prev),
        )
    }

    /** Index of the first broken record, or null when the chain verifies. */
    fun verify(records: List<AuditRecord>): Int? {
        var expectedPrev = GENESIS
        records.forEachIndexed { index, record ->
            if (record.seq != index + 1L) return index
            if (record.prevHash != expectedPrev) return index
            val recomputed = hashOf(
                record.seq,
                record.timestampMillis,
                record.actor,
                record.action,
                record.before,
                record.after,
                record.prevHash,
            )
            if (recomputed != record.hash) return index
            expectedPrev = record.hash
        }
        return null
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun field(value: String): String = "${value.length}:$value"
}
