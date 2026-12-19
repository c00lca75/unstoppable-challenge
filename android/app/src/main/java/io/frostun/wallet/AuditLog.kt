package io.frostun.wallet

import org.json.JSONObject
import java.io.File

/**
 * Append-only, hash-chained local audit log (`wallet/audit.log`, one JSON
 * object per line).
 *
 * It records role and composition changes with timestamp, actor and the
 * before/after value. This is a local, tamper-evident log — not a consensus
 * record and not anchored on-chain.
 */
class AuditLog(private val file: File) {

    fun read(): List<AuditRecord> = readWithStatus().first

    fun readWithStatus(): Pair<List<AuditRecord>, Boolean> {
        if (!file.exists()) return emptyList<AuditRecord>() to false
        val records = mutableListOf<AuditRecord>()
        var malformed = false
        try {
            file.forEachLine { raw ->
                if (raw.isNotBlank()) {
                    val parsed = parse(raw)
                    if (parsed == null) malformed = true else records.add(parsed)
                }
            }
        } catch (_: Throwable) {
            return records to true
        }
        return records to malformed
    }

    fun append(actor: String, action: String, before: String, after: String): AuditRecord {
        val record = AuditChain.append(
            read(),
            actor = actor,
            action = action,
            before = before,
            after = after,
            timestampMillis = System.currentTimeMillis(),
        )
        // Best effort: a full/read-only disk must not crash a wallet operation.
        try {
            file.parentFile?.mkdirs()
            file.appendText(record.toJson().toString() + "\n")
        } catch (_: Throwable) {
            // The role change still applies; the UI reports the chain state.
        }
        return record
    }

    fun verified(): Boolean {
        val (records, malformed) = readWithStatus()
        return !malformed && AuditChain.verify(records) == null
    }

    fun clear() {
        if (file.exists()) file.delete()
    }

    private fun parse(raw: String): AuditRecord? = try {
        val o = JSONObject(raw)
        AuditRecord(
            seq = o.getLong("seq"),
            timestampMillis = o.getLong("ts"),
            actor = o.optString("actor", ""),
            action = o.optString("action", ""),
            before = o.optString("before", ""),
            after = o.optString("after", ""),
            prevHash = o.optString("prev", ""),
            hash = o.optString("hash", ""),
        )
    } catch (_: Throwable) {
        null
    }

    private fun AuditRecord.toJson(): JSONObject = JSONObject().apply {
        put("seq", seq)
        put("ts", timestampMillis)
        put("actor", actor)
        put("action", action)
        put("before", before)
        put("after", after)
        put("prev", prevHash)
        put("hash", hash)
    }
}
