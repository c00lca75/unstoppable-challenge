package io.frostun.wallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewPolicyTest {

    private val ak = "ab".repeat(32)
    private val vaultAddress = "utest1vaultaddress"
    private val intent = "cd".repeat(32)
    private val sighash = "ef".repeat(32)

    private fun view(
        intentHashHex: String = intent,
        sighashHex: String = sighash,
        network: String = "testnet",
        vaultAkHex: String = ak,
        recipient: String = "utest1recipient",
        amountZat: Long = 120_000_000L,
        feeZat: Long = 10_000L,
        memo: String = "",
        outputs: List<String> = listOf("utest1recipient amount=1.2", "utest1vaultaddress change"),
        unknownOutputs: List<String> = emptyList(),
        spends: Int = 1,
    ) = SignerTxViewData(
        intentHashHex, sighashHex, network, vaultAkHex, recipient,
        amountZat, feeZat, memo, outputs, unknownOutputs, spends,
    )

    @Test
    fun `well formed testnet transaction can be approved`() {
        val decision = ReviewPolicy.evaluate(view(), ak, vaultAddress)
        assertTrue(decision.reasons.toString(), decision.canApprove)
        assertTrue(decision.changeDetected)
        assertTrue(decision.recipientListedInOutputs)
        assertTrue(decision.warnings.contains(ReviewPolicy.IRREVERSIBLE_WARNING))
    }

    @Test
    fun `unknown outputs always block approval`() {
        val decision = ReviewPolicy.evaluate(
            view(unknownOutputs = listOf("script output that cannot be decoded")),
            ak,
            vaultAddress,
        )
        assertFalse(decision.canApprove)
        assertTrue(decision.reasons.any { it.contains("cannot classify") })
    }

    @Test
    fun `vault key mismatch blocks approval`() {
        val decision = ReviewPolicy.evaluate(view(vaultAkHex = "99".repeat(32)), ak, vaultAddress)
        assertFalse(decision.canApprove)
        assertTrue(decision.reasons.any { it.contains("different vault key") })
    }

    @Test
    fun `missing intent hash blocks approval`() {
        val decision = ReviewPolicy.evaluate(view(intentHashHex = ""), ak, vaultAddress)
        assertFalse(decision.canApprove)
    }

    @Test
    fun `mainnet transaction is refused by this testnet build`() {
        val decision = ReviewPolicy.evaluate(view(network = "mainnet"), ak, vaultAddress)
        assertFalse(decision.canApprove)
        assertTrue(decision.reasons.any { it.contains("testnet-only") })
    }

    @Test
    fun `network must be reported`() {
        val decision = ReviewPolicy.evaluate(view(network = ""), ak, vaultAddress)
        assertFalse(decision.canApprove)
    }

    @Test
    fun `zero amount and negative fee are refused`() {
        assertFalse(ReviewPolicy.evaluate(view(amountZat = 0), ak, vaultAddress).canApprove)
        assertFalse(ReviewPolicy.evaluate(view(feeZat = -1), ak, vaultAddress).canApprove)
    }

    @Test
    fun `blank recipient is refused`() {
        assertFalse(ReviewPolicy.evaluate(view(recipient = ""), ak, vaultAddress).canApprove)
    }

    @Test
    fun `request intent must match inspected intent`() {
        val decision = ReviewPolicy.evaluate(
            view(),
            ak,
            vaultAddress,
            requestIntentHashHex = "11".repeat(32),
        )
        assertFalse(decision.canApprove)
        assertFalse(decision.intentMatchesRequest)
    }

    @Test
    fun `high fee is a warning not a block`() {
        val decision = ReviewPolicy.evaluate(view(feeZat = 2_000_000L), ak, vaultAddress)
        assertTrue(decision.canApprove)
        assertTrue(decision.warnings.any { it.contains("unusually high") })
    }

    @Test
    fun `missing output breakdown warns but can still be approved`() {
        val decision = ReviewPolicy.evaluate(view(outputs = emptyList()), ak, vaultAddress)
        assertTrue(decision.canApprove)
        assertTrue(decision.warnings.any { it.contains("output breakdown") })
        assertFalse(decision.changeDetected)
    }

    @Test
    fun `hex helper accepts only the requested length`() {
        assertTrue(ReviewPolicy.isHex("AB".repeat(32), 64))
        assertFalse(ReviewPolicy.isHex("zz".repeat(32), 64))
        assertFalse(ReviewPolicy.isHex("ab", 64))
    }
}
