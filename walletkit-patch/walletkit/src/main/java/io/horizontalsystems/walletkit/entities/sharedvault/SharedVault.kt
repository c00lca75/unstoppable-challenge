package io.horizontalsystems.walletkit.entities.sharedvault

/**
 * EXPERIMENTAL — 2-of-3 Orchard FROST shared vault.
 *
 * This models the *public* parameters of a shared vault. It is deliberately NOT
 * yet merged into the sealed `AccountType` in `entities/Account.kt`, because that
 * would require updating every exhaustive `when` over `AccountType` across the app,
 * and this prototype was written without an Android build to verify them. See
 * `FROST_WALLETKIT_INTEGRATION.md` §Stage B for the exact merge steps and the list
 * of `when` sites to update.
 *
 * INVARIANTS:
 * - contains NO spending key and NO FROST share; only public viewing/params;
 * - the vault's `ak` (group key) is FROST, so no single participant can spend;
 * - scanning uses the group UFVK exactly like a normal view-only Zcash account.
 */
data class SharedVault(
    /** Local identifier of this vault (random, not derived from keys). */
    val vaultId: String,
    /** Orchard Unified Full Viewing Key of the group (`uview1…`/`uviewtest1…`). */
    val groupUfvk: String,
    /** Birthday height for scanning. */
    val birthdayHeight: Long,
    /** This device's participant id ("1"/"2"/"3"). */
    val participantId: String,
    /** Group spend-authorizing public key `ak`, 32-byte hex (public). */
    val groupKeyHex: String,
    /** Threshold and group size for this vault. */
    val threshold: Int = 2,
    val maxSigners: Int = 3,
) {
    /**
     * A vault cannot be opened for spending from public data alone: the local
     * FROST share must be present in [ShareStore] and at least [threshold] signers
     * must cooperate. There is intentionally no `spendingKey` field.
     */
    fun hasLocalShare(store: ShareStore): Boolean =
        store.load(vaultId, participantId) != null
}
