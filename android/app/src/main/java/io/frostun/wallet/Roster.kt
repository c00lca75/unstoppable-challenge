package io.frostun.wallet

/**
 * One roster slot as returned by `rosterAdopt` / `rosterState`:
 * `{ slot, fingerprint, identityPubHex, verifyingShareHex }`.
 */
data class RosterSlotView(
    val slot: String,
    val fingerprint: String,
    val identityPubHex: String,
    val verifyingShareHex: String,
) {
    fun shortFingerprint(): String = IdentityDisplay.short(fingerprint)
}

/**
 * Parsed roster summary. The Rust side returns this JSON from both
 * `rosterAdopt` and `rosterState`:
 *
 * ```json
 * { "rosterHashHex": "…", "threshold": 2, "maxSigners": 3,
 *   "slots": [{"slot": 1, "fingerprint": "…", "identityPubHex": "…",
 *              "verifyingShareHex": "…"}],
 *   "adopted": [1], "missing": [2, 3] }
 * ```
 *
 * Parsing is intentionally tolerant (snake_case aliases, numeric or padded
 * string slots) and pure: a small JSON reader keeps it unit-testable on the JVM.
 */
data class RosterSummary(
    val rosterHashHex: String,
    val threshold: Int,
    val maxSigners: Int,
    val slots: List<RosterSlotView>,
    val adopted: List<String>,
    val missing: List<String>,
) {
    val complete: Boolean get() = slots.isNotEmpty() && missing.isEmpty()

    /**
     * Slots the roster binds a device identity to. [adopted] only names the slots
     * bound by the call that returned this summary (empty when the state is just
     * read), so it cannot tell on its own who has joined.
     */
    val joined: List<String>
        get() = (
            slots.filter { it.identityPubHex.isNotBlank() }.map { normalizeSlot(it.slot) } +
                adopted.map { normalizeSlot(it) }
            ).toSet().minus(missing.map { normalizeSlot(it) }.toSet()).sorted()

    /**
     * Message shown to the user while some devices have not joined the roster.
     * Returns null when the roster is complete.
     */
    fun missingMessage(): String? {
        if (missing.isEmpty()) return null
        val list = missing.joinToString(", ")
        return "Waiting for device(s) in roster slot(s) $list. Each of those devices must run " +
            "“Secure this vault with device identities” before it can sign."
    }

    fun slotFor(slot: String): RosterSlotView? =
        slots.firstOrNull { RosterSummary.normalizeSlot(it.slot) == RosterSummary.normalizeSlot(slot) }

    companion object {
        /** Returns null for an empty/blank string (no roster) or unreadable JSON. */
        fun parse(json: String): RosterSummary? {
            val trimmed = json.trim()
            if (trimmed.isEmpty()) return null
            val root = try {
                MiniJson.parse(trimmed)
            } catch (_: Throwable) {
                return null
            }
            val map = root as? Map<*, *> ?: return null
            val hash = (map["rosterHashHex"] as? String)
                ?: (map["roster_hash_hex"] as? String)
                ?: return null
            if (hash.isBlank()) return null

            val slots = (map["slots"] as? List<*>)?.mapNotNull { raw ->
                val slot = raw as? Map<*, *> ?: return@mapNotNull null
                RosterSlotView(
                    slot = normalizeSlot(slot["slot"]),
                    fingerprint = stringOf(slot["fingerprint"]),
                    identityPubHex = stringOf(slot["identityPubHex"] ?: slot["identity_pub_hex"]),
                    verifyingShareHex = stringOf(slot["verifyingShareHex"] ?: slot["verifying_share_hex"]),
                )
            } ?: emptyList()

            return RosterSummary(
                rosterHashHex = hash.trim(),
                threshold = intOf(map["threshold"]),
                maxSigners = intOf(map["maxSigners"] ?: map["max_signers"]),
                slots = slots,
                adopted = labelsOf(map["adopted"]),
                missing = labelsOf(map["missing"]),
            )
        }

        fun normalizeSlot(raw: Any?): String = when (raw) {
            null -> ""
            is Number -> "%02d".format(raw.toLong())
            is String -> {
                val value = raw.trim()
                if (value.isNotEmpty() && value.all { it.isDigit() }) {
                    value.padStart(2, '0')
                } else {
                    value
                }
            }
            else -> raw.toString()
        }

        private fun stringOf(raw: Any?): String = when (raw) {
            null -> ""
            is String -> raw
            else -> raw.toString()
        }

        private fun intOf(raw: Any?): Int = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: 0
            else -> 0
        }

        private fun labelsOf(raw: Any?): List<String> =
            (raw as? List<*>)?.map { normalizeSlot(it) }?.filter { it.isNotEmpty() } ?: emptyList()
    }
}

/**
 * Transient adoption-confirmation state.
 *
 * The roster hash is remembered in memory only. [begin] arms confirmation for a
 * roster, [confirm] only accepts that exact roster, [cancelPending] drops a
 * pending confirmation (back navigation) and [reset] clears everything
 * (process/activity death). Nothing is persisted, so a restart requires a fresh
 * out-of-band comparison.
 */
class AdoptionConfirmation {
    private var pending: String? = null
    private var confirmed: String? = null

    fun begin(rosterHashHex: String): String {
        val hash = rosterHashHex.trim().lowercase()
        pending = hash
        return hash
    }

    fun pendingHash(): String? = pending

    fun confirm(rosterHashHex: String): Boolean {
        val hash = rosterHashHex.trim().lowercase()
        if (hash.isEmpty()) return false
        // Requires an armed confirmation for this exact roster. After back
        // navigation (cancelPending) or a restart the user must load/re-render
        // the roster and compare the fingerprints again.
        if (pending != hash) return false
        confirmed = hash
        pending = null
        return true
    }

    fun cancelPending() {
        pending = null
    }

    fun reset() {
        pending = null
        confirmed = null
    }

    fun confirmedHash(): String? = confirmed

    fun isConfirmed(rosterHashHex: String): Boolean =
        confirmed != null && confirmed == rosterHashHex.trim().lowercase()
}

/** Process-wide adoption state (memory only). */
object RosterAdoptions {
    val state: AdoptionConfirmation = AdoptionConfirmation()
}

/**
 * Minimal JSON reader for the roster payload. Deliberately not `org.json`:
 * unit tests run on the JVM where Android's JSON implementation is a stub.
 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        require(parser.atEnd()) { "trailing characters in JSON" }
        return value
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun readValue(): Any? {
            skipWhitespace()
            require(index < text.length) { "unexpected end of JSON" }
            return when (val c = text[index]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else -> {
                    if (c == '-' || c.isDigit()) readNumber()
                    else throw IllegalArgumentException("unexpected '$c' in JSON")
                }
            }
        }

        private fun readObject(): Map<String, Any?> {
            index++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return map
            }
            while (true) {
                skipWhitespace()
                require(index < text.length && text[index] == '"') { "expected object key" }
                val key = readString()
                skipWhitespace()
                require(index < text.length && text[index] == ':') { "expected ':'" }
                index++
                map[key] = readValue()
                skipWhitespace()
                require(index < text.length) { "unterminated object" }
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return map
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}'")
                }
            }
        }

        private fun readArray(): List<Any?> {
            index++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                require(index < text.length) { "unterminated array" }
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return list
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']'")
                }
            }
        }

        private fun readString(): String {
            index++ // opening quote
            val out = StringBuilder()
            while (true) {
                require(index < text.length) { "unterminated string" }
                val c = text[index++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        require(index < text.length) { "unterminated escape" }
                        when (val escaped = text[index++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                require(index + 4 <= text.length) { "bad unicode escape" }
                                out.append(text.substring(index, index + 4).toInt(16).toChar())
                                index += 4
                            }
                            else -> throw IllegalArgumentException("bad escape \\$escaped")
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun readNumber(): Any {
            val start = index
            if (text[index] == '-') index++
            while (index < text.length && text[index].isDigit()) index++
            var fractional = false
            if (index < text.length && text[index] == '.') {
                fractional = true
                index++
                while (index < text.length && text[index].isDigit()) index++
            }
            if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                fractional = true
                index++
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                while (index < text.length && text[index].isDigit()) index++
            }
            val raw = text.substring(start, index)
            return if (fractional) raw.toDouble() else (raw.toLongOrNull() ?: raw.toDouble())
        }

        private fun readLiteral(word: String, value: Any?): Any? {
            require(text.startsWith(word, index)) { "expected '$word'" }
            index += word.length
            return value
        }
    }
}
