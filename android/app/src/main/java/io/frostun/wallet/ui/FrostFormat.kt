package io.frostun.wallet.ui

/**
 * Pure formatting rules of the Frost Wallet design (docs/design/DESIGN_SYSTEM.md).
 * No Android types here, so the JVM tests cover them.
 */
object FrostFormat {
    const val ZAT_PER_ZEC = 100_000_000L

    /**
     * Zatoshi → ZEC text, never rounded: all 8 decimals are kept, trailing zeros
     * are trimmed down to [minDecimals]. A signer must see the exact amount.
     * `125_000_000` → `1.2500`; `1` → `0.00000001`; `-40_000_000` → `-0.4000`.
     */
    fun zec(zat: Long, minDecimals: Int = 4): String {
        require(minDecimals in 0..8) { "minDecimals must be 0..8" }
        val negative = zat < 0
        // Long.MIN_VALUE has no positive counterpart; work on the unsigned magnitude.
        val abs = if (negative) zat.toULong().inv() + 1uL else zat.toULong()
        val whole = abs / ZAT_PER_ZEC.toULong()
        var frac = (abs % ZAT_PER_ZEC.toULong()).toString().padStart(8, '0')
        while (frac.length > minDecimals && frac.endsWith('0')) frac = frac.dropLast(1)
        val body = if (frac.isEmpty()) whole.toString() else "$whole.$frac"
        return if (negative) "-$body" else body
    }

    /** Signed amount for history rows: `+3.0000`, `−0.4000` (U+2212 minus, as in the design). */
    fun signedZec(zat: Long, minDecimals: Int = 4): String = when {
        zat > 0 -> "+" + zec(zat, minDecimals)
        zat < 0 -> "\u2212" + zec(zat, minDecimals).removePrefix("-")
        else -> zec(0, minDecimals)
    }

    /**
     * Groups a hex fingerprint or hash for reading aloud: `7f3a19c2` → `7F3A 19C2`.
     * Non-hex separators already present are dropped first.
     */
    fun groupHex(hex: String, group: Int = 4, maxGroups: Int = Int.MAX_VALUE): String {
        require(group > 0) { "group must be positive" }
        val clean = hex.filter { it.isLetterOrDigit() }.uppercase()
        return clean.chunked(group).take(maxGroups).joinToString(" ")
    }

    /** Short form for lists: first and last [side] characters, `utest1q8…9k2f`. */
    fun shortAddress(address: String, side: Int = 6): String {
        val a = address.trim()
        return if (a.length <= side * 2 + 1) a else a.take(side) + "\u2026" + a.takeLast(side)
    }

    /**
     * Splits an address into (head, middle, tail) so the head and tail can be
     * drawn strong and the middle weak. People compare the ends; the full
     * address is always shown. Short addresses come back whole as the head.
     */
    /** Zero-width space: a line-break opportunity that draws nothing. */
    const val BREAK = '\u200B'

    /**
     * [s] with a [BREAK] after every [every] characters, so a long hex run wraps
     * at a group edge. Display only: never copy the result as an address.
     */
    fun breakable(s: String, every: Int = 4): String {
        require(every > 0) { "every must be positive" }
        return s.chunked(every).joinToString(BREAK.toString())
    }

    fun addressParts(address: String, head: Int = 6, tail: Int = 6): Triple<String, String, String> {
        val a = address.trim()
        if (a.length <= head + tail) return Triple(a, "", "")
        return Triple(a.take(head), a.substring(head, a.length - tail), a.takeLast(tail))
    }
}
