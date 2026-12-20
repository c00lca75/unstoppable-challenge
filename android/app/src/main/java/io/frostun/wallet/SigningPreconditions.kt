package io.frostun.wallet

sealed class InitiatorCheck {
    object Ready : InitiatorCheck()
    data class Refused(val reason: String) : InitiatorCheck()
}

/**
 * Pure preconditions for starting a roster-bound distributed signing session.
 *
 * The ordering matters: a missing bridge (bindings not regenerated) is reported
 * before we touch identities or the relay, so the initiator never silently falls
 * back to the legacy blind path.
 *
 * Quorum rule: a vault is signable as soon as at least `threshold` roster slots
 * have adopted it — the remaining devices may stay offline. This device must be
 * one of the adopted slots.
 */
object SigningPreconditions {

    fun initiator(
        pczt: ByteArray,
        spends: Int,
        bridgeAvailable: Boolean,
        identityFingerprint: String?,
        roster: RosterSummary?,
        ownSlot: String,
        confirmedRosterHash: String?,
    ): InitiatorCheck {
        if (!bridgeAvailable) {
            return InitiatorCheck.Refused(
                "This build cannot start roster-bound signing: the regenerated UniFFI " +
                    "bindings are missing (distributedSignStartPczt). Rebuild the app with " +
                    "the new Rust core. Nothing was signed.",
            )
        }
        if (pczt.isEmpty()) {
            return InitiatorCheck.Refused("There is no PCZT to sign. Build the transaction again.")
        }
        // Multiple own spends are allowed when they share one alpha. The
        // cryptographic same-alpha rule (`single_own_spend_alpha`) is enforced in
        // Rust on the inspected PCZT; the app only requires at least one spend.
        if (spends < 1) {
            return InitiatorCheck.Refused(
                "There is no shielded spend in this PCZT. Build the transaction again.",
            )
        }
        if (identityFingerprint.isNullOrBlank()) {
            return InitiatorCheck.Refused(
                "No device identity is available. Rebuild with the new Rust core and retry.",
            )
        }
        if (roster == null) {
            return InitiatorCheck.Refused(
                "This vault has no roster yet. Open Participants → “Secure this vault with " +
                    "device identities” first.",
            )
        }

        if (roster.threshold < 2) {
            return InitiatorCheck.Refused(
                "The vault roster threshold is ${roster.threshold}; roster-bound signing " +
                    "requires at least 2.",
            )
        }

        val slot = RosterSummary.normalizeSlot(ownSlot)
        if (slot.isEmpty()) {
            return InitiatorCheck.Refused(
                "This device's roster slot is unknown, so it cannot start roster-bound signing.",
            )
        }
        if (roster.slotFor(slot) == null) {
            return InitiatorCheck.Refused(
                "This device (roster slot $slot) is not part of the vault roster. Join the " +
                    "vault on this device first.",
            )
        }

        val adopted = roster.joined.toSet()
        if (slot !in adopted) {
            return InitiatorCheck.Refused(
                "This device (roster slot $slot) has not adopted the vault roster. Open " +
                    "Participants → “Secure this vault with device identities” on this " +
                    "device before signing.",
            )
        }
        val boundFingerprint = hexOnly(roster.slotFor(slot)?.fingerprint.orEmpty())
        if (boundFingerprint.isNotEmpty() && boundFingerprint != hexOnly(identityFingerprint)) {
            return InitiatorCheck.Refused(
                "Roster slot $slot is bound to another device identity, not this phone's. " +
                    "Nothing was signed.",
            )
        }

        if (adopted.size < roster.threshold) {
            val missingText = if (roster.missing.isNotEmpty()) {
                " Missing slot(s): ${roster.missing.joinToString(", ")}."
            } else {
                ""
            }
            return InitiatorCheck.Refused(
                "Only ${adopted.size} of ${roster.maxSigners} roster slot(s) have adopted the " +
                    "roster; the threshold is ${roster.threshold}.$missingText Each missing " +
                    "device must run “Secure this vault with device identities” before signing.",
            )
        }

        if (confirmedRosterHash.isNullOrBlank() ||
            !roster.rosterHashHex.equals(confirmedRosterHash, ignoreCase = true)
        ) {
            return InitiatorCheck.Refused(
                "Compare the roster fingerprints out of band and confirm them in " +
                    "Settings → “Device identities and roster” before signing.",
            )
        }
        return InitiatorCheck.Ready
    }

    private fun hexOnly(text: String): String = text.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
}
