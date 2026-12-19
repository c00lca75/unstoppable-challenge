package io.frostun.wallet

/**
 * Formatting helpers for Ed25519 identity fingerprints.
 *
 * The fingerprint is a public, non-secret value (hex). Display is deliberately
 * grouped and shortened so two people can compare it out of band without
 * reading 64 characters. Pure functions; no Android imports.
 */
object IdentityDisplay {
    const val UNAVAILABLE: String = "—"

    /** Lowercase hex without separators, for comparison. */
    fun normalize(fingerprint: String): String =
        fingerprint.trim().lowercase().replace("-", "").replace(" ", "")

    /**
     * `a1b2c3d4e5f67890…` → `A1B2-C3D4-E5F6-7890…`.
     * Falls back to [UNAVAILABLE] for blank input and does not add an ellipsis
     * when the whole fingerprint fits.
     */
    fun short(
        fingerprint: String,
        groups: Int = 4,
        groupSize: Int = 4,
    ): String {
        val hex = normalize(fingerprint)
        if (hex.isEmpty()) return UNAVAILABLE
        val take = (groups.coerceAtLeast(1)) * (groupSize.coerceAtLeast(1))
        val head = hex.take(take)
        val grouped = head.chunked(groupSize.coerceAtLeast(1)).joinToString("-").uppercase()
        return if (hex.length > take) "$grouped…" else grouped
    }

    /** Constant-ish comparison for UI/out-of-band checks (not a secret). */
    fun matches(a: String, b: String): Boolean {
        val left = normalize(a)
        return left.isNotEmpty() && left == normalize(b)
    }
}
