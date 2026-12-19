package io.frostun.wallet

/**
 * Roles are an **application policy**, not a protocol rule.
 *
 * Every participant still holds an ordinary FROST key share: any M shares can
 * produce a valid signature, whatever role this app attaches to them. The
 * auditor role only removes the signing UI/logic path on this device; it cannot
 * stop the same share from being used by another client. Cryptographic
 * enforcement needs a policy key / nested threshold (not implemented).
 */
enum class ParticipantRole(
    val id: String,
    val defaultLabel: String,
    val canSign: Boolean,
) {
    DIRECTOR("director", "Director", true),
    ACCOUNTANT("accountant", "Accountant", true),
    BACKUP("backup", "Backup", true),
    AUDITOR("auditor", "Auditor", false),
    ;

    companion object {
        fun fromId(raw: String?): ParticipantRole? {
            val value = raw?.trim()?.lowercase() ?: return null
            return values().firstOrNull { it.id == value }
        }

        fun signingRoles(): List<ParticipantRole> = values().filter { it.canSign }
    }
}

/**
 * Pure role policy. No Android dependencies so it can be unit-tested on the JVM.
 */
object Roles {
    /** Shown in the UI and docs whenever roles are displayed. */
    const val DISCLAIMER: String =
        "Roles are application policy; any M shares can still sign. " +
            "Cryptographic enforcement requires a policy key or a nested threshold " +
            "(not implemented)."

    private const val DIRECTOR_SLOT = "01"
    private const val ACCOUNTANT_SLOT = "02"

    /** Backward-compatible defaults for accounts created before roles existed. */
    fun defaultRoles(participants: List<String>): Map<String, String> =
        participants.associateWith { id ->
            when (id) {
                DIRECTOR_SLOT -> ParticipantRole.DIRECTOR.id
                ACCOUNTANT_SLOT -> ParticipantRole.ACCOUNTANT.id
                else -> ParticipantRole.BACKUP.id
            }
        }

    /**
     * Merge stored role ids with defaults, ignoring entries for unknown
     * participants and invalid role ids (never trust persisted strings).
     */
    fun effectiveRoles(
        participants: List<String>,
        stored: Map<String, String>,
    ): Map<String, String> {
        val defaults = defaultRoles(participants)
        val out = LinkedHashMap<String, String>()
        participants.forEach { id ->
            val explicit = ParticipantRole.fromId(stored[id])?.id
            out[id] = explicit ?: defaults[id] ?: ParticipantRole.BACKUP.id
        }
        return out
    }

    fun roleOf(
        participants: List<String>,
        stored: Map<String, String>,
        participantId: String,
    ): ParticipantRole =
        ParticipantRole.fromId(effectiveRoles(participants, stored)[participantId])
            ?: ParticipantRole.BACKUP

    fun roleIdOf(
        participants: List<String>,
        stored: Map<String, String>,
        participantId: String,
    ): String = roleOf(participants, stored, participantId).id

    /** Auditor shares never reach a signing call. */
    fun canSign(
        participants: List<String>,
        stored: Map<String, String>,
        participantId: String,
    ): Boolean = roleOf(participants, stored, participantId).canSign

    /** Local shares that are allowed to take part in signing. */
    fun signerIds(
        participants: List<String>,
        stored: Map<String, String>,
        localIds: List<String>,
    ): List<String> = localIds.filter { participants.contains(it) && canSign(participants, stored, it) }

    /** Local shares that are view-only. */
    fun auditorIds(
        participants: List<String>,
        stored: Map<String, String>,
        localIds: List<String>,
    ): List<String> = localIds.filter { participants.contains(it) && !canSign(participants, stored, it) }

    fun withChange(
        participants: List<String>,
        stored: Map<String, String>,
        participantId: String,
        role: ParticipantRole,
    ): Map<String, String> {
        require(participants.contains(participantId)) { "Unknown participant $participantId" }
        val next = LinkedHashMap(effectiveRoles(participants, stored))
        next[participantId] = role.id
        return next
    }

    /** Returns a warning when the local policy leaves fewer signers than the threshold. */
    fun policyWarning(
        participants: List<String>,
        stored: Map<String, String>,
        threshold: Int,
    ): String? {
        val signers = participants.count { canSign(participants, stored, it) }
        if (signers >= threshold) return null
        return "Only $signers signing participant(s) remain, but the threshold is $threshold. " +
            "Signing will be blocked by this app until a role changes."
    }

    /** Human-readable list of signer roles for a participant set. */
    fun describe(participants: List<String>, stored: Map<String, String>): String =
        effectiveRoles(participants, stored).entries.joinToString(", ") { (id, role) -> "$id=$role" }
}
