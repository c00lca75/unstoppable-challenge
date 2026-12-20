package io.frostun.wallet.ui

import io.frostun.wallet.ReviewPolicy
import io.frostun.wallet.SignRequestData
import io.frostun.wallet.SignerTxViewData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignerReviewMappingTest {

    private val ak = "a".repeat(64)
    private val vault = "b".repeat(86)
    private val payee = "c".repeat(86)
    private val intent = "9c4e51b0" + "0".repeat(48) + "77d3a1d0"

    private fun out(recipient: String, value: Long, pool: String = "orchard") =
        "actionIndex=0, memo=, memoKnown=true, pool=$pool, recipientHex=$recipient, userAddress=, valueZat=$value"

    private fun view(
        outputs: List<String> = listOf(out(payee, 125_000_000), out(vault, 422_990_000), out("d".repeat(86), 0)),
        unknown: List<String> = emptyList(),
        network: String = "testnet",
    ) = SignerTxViewData(
        intentHashHex = intent, sighashHex = "e".repeat(64), network = network, vaultAkHex = ak,
        recipient = payee, amountZat = 125_000_000, feeZat = 10_000, memo = "INV-0043",
        outputs = outputs, unknownOutputs = unknown, spends = 2,
    )

    private val request = SignRequestData(
        requestId = "f".repeat(32), intentHashHex = intent, initiator = 1, threshold = 2,
        sessionId = "1".repeat(32), vaultAkHex = ak,
    )

    private fun map(v: SignerTxViewData, extra: List<String> = emptyList(), threshold: Int = 2) =
        SignerReviewMapping.model(
            view = v, request = request,
            decision = ReviewPolicy.evaluate(v, ak, vault, request.intentHashHex),
            extraRefusals = extra, expectedAkHex = ak, vaultAddress = vault,
            threshold = threshold, participants = 3, requesterRole = "Director",
            deviceFingerprint = "7F3A-19C2-88D0-4B1E\u2026",
        )

    @Test
    fun cleanRequestCanBeApproved() {
        val m = map(view())
        assertTrue(m.canApprove)
        assertEquals("participant 01 \u00b7 Director", m.requester)
        assertEquals("Orchard receiver", m.recipientKind)
        assertEquals(1, m.paymentOutputs)
        assertEquals(1, m.changeOutputs)
        assertEquals(422_990_000L, m.changeZat)
        assertEquals("Orchard", m.pool)
        assertEquals("2 of 3", m.signatureLabel)
        assertTrue(m.checks.contains("Every output decoded on this phone"))
        assertTrue(m.checks.contains("Change returns to this vault's address"))
        // The irreversibility note is the screen footnote, not a warning.
        assertFalse(m.warnings.contains(ReviewPolicy.IRREVERSIBLE_WARNING))
    }

    @Test
    fun unknownOutputBlocksAndShowsNoChecks() {
        val m = map(view(unknown = listOf("orchard action 2: note encrypted under an unknown outgoing viewing key")))
        assertFalse(m.canApprove)
        assertTrue(m.checks.isEmpty())
        assertTrue(m.refusals.any { it.contains("cannot classify") })
    }

    @Test
    fun mainnetAndExtraReasonsBlock() {
        assertFalse(map(view(network = "mainnet")).canApprove)
        val extra = "The request threshold does not match this vault's threshold."
        val m = map(view(), extra = listOf(extra))
        assertFalse(m.canApprove)
        assertTrue(m.refusals.contains(extra))
    }

    @Test
    fun badVaultThresholdBlocks() {
        assertFalse(map(view(), threshold = 1).canApprove)
        assertFalse(map(view(), threshold = 4).canApprove)
    }

    @Test
    fun changeValueUnknownWhenNotReported() {
        val m = map(view(outputs = listOf(out(payee, 125_000_000), "pool=orchard, recipientHex=$vault")))
        assertEquals(1, m.changeOutputs)
        assertNull(m.changeZat)
        assertEquals("to the vault address", m.changeLabel)
    }

    @Test
    fun outputsAreReadableAndUnknownsKept() {
        val m = map(view())
        assertEquals("payment \u00b7 1.2500 ZEC \u00b7 cccccc\u2026cccccc", m.outputs[0])
        assertEquals("change \u00b7 4.2299 ZEC \u00b7 bbbbbb\u2026bbbbbb", m.outputs[1])
        assertEquals("padding \u00b7 0.0000 ZEC \u00b7 dddddd\u2026dddddd", m.outputs[2])
        // Unparseable lines are shown as they came.
        assertEquals("something odd", SignerReviewMapping.describeOutput("something odd", vault, false))
        val unknown = "orchard action 2: recipient redacted"
        assertEquals(listOf(unknown), map(view(unknown = listOf(unknown))).unknownOutputs)
    }

    private fun own(v: SignerTxViewData, proposalSighash: String?) = SignerReviewMapping.model(
        view = v, request = null, decision = ReviewPolicy.evaluate(v, ak, vault),
        extraRefusals = emptyList(), expectedAkHex = ak, vaultAddress = vault,
        threshold = 2, participants = 3, requesterRole = null, deviceFingerprint = null,
        proposalSighashHex = proposalSighash,
    )

    @Test
    fun ownPaymentNeedsTheProposalSighash() {
        val ok = own(view(), "e".repeat(64))
        assertTrue(ok.canApprove)
        assertNull(ok.requester)
        assertTrue(ok.checks.contains("Signed message equals this proposal"))
        assertFalse(ok.checks.contains("Intent hash matches the request"))
        assertFalse(ok.technical.any { it.first == "Request" })
        assertEquals("1.2501 ZEC", ok.totalLabel)

        val changed = own(view(), "f".repeat(64))
        assertFalse(changed.canApprove)
        assertTrue(changed.refusals.contains("The inspected sighash does not match the proposal."))
        assertFalse(own(view(), null).canApprove)
    }

    @Test
    fun helpers() {
        assertEquals(10_000L, SignerReviewMapping.valueOf("pool=orchard, valueZat=10000"))
        assertNull(SignerReviewMapping.valueOf("pool=orchard"))
        assertEquals("Orchard + Ironwood", SignerReviewMapping.poolsOf(listOf(out(payee, 1), out(vault, 2, "ironwood"))))
        assertEquals("shielded", SignerReviewMapping.poolsOf(emptyList()))
        assertEquals("Unified address", SignerReviewMapping.recipientKind("utest1qqq"))
        assertEquals("not reported", SignerReviewMapping.recipientKind(""))
    }

    @Test
    fun changeToTheInternalAddressIsChangeWhenTheCoreSaysSo() {
        val internal = "e".repeat(86)
        val changeOut = "actionIndex=1, isChange=true, memo=, memoKnown=true, pool=orchard, " +
            "recipientHex=$internal, userAddress=, valueZat=422990000"
        val m = map(view(outputs = listOf(out(payee, 125_000_000), changeOut, out("d".repeat(86), 0))))
        assertEquals(422_990_000L, m.changeZat)
        assertTrue(SignerReviewMapping.isChange(changeOut, vault))
        assertFalse(SignerReviewMapping.isChange(out(payee, 1), vault))
        assertTrue(SignerReviewMapping.isChange(out(vault, 1), vault))
    }
}
