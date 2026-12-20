package io.frostun.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenModelsTest {

    private fun model(refusals: List<String> = emptyList(), amount: Long = 125_000_000, threshold: Int = 2) = ReviewModel(
        requester = "Director", requesterFingerprint = "7f3a19c288d04b1e",
        amountZat = amount, recipient = "u1rk3v9mz2c0yq4wn7h8xg5q8e2rk", recipientKind = "Orchard address",
        memo = "INV-0043", network = "Zcash testnet \u00b7 NU6", feeZat = 10_000, changeZat = 422_990_000,
        spendCount = 2, pool = "Orchard", paymentOutputs = 1, changeOutputs = 1,
        checks = listOf("Every output decoded"), intentHashHex = "9c4e51b0aa11bb22cc33dd4477d3a1d0",
        threshold = threshold, participants = 3, refusals = refusals,
    )

    @Test
    fun approveOnlyWithoutRefusals() {
        assertTrue(model().canApprove)
        assertFalse(model(refusals = listOf("Output 3 is under an unknown key")).canApprove)
        assertFalse(model(amount = 0).canApprove)
        assertFalse(model(threshold = 4).canApprove)
        assertFalse(model(threshold = 1).canApprove)
    }

    @Test
    fun labels() {
        val m = model()
        assertEquals("2 of 3", m.signatureLabel)
        assertEquals("1 payment + 1 change", m.outputsLabel)
        assertEquals("2 notes", m.spendsLabel)
        assertEquals("9c4e 51b0 \u2026 77d3 a1d0", m.intentShort)
        assertEquals("1 payment", m.copy(changeOutputs = 0).outputsLabel)
        assertEquals("not reported", m.copy(paymentOutputs = 0, changeOutputs = 0).outputsLabel)
        assertEquals("1 note", m.copy(spendCount = 1).spendsLabel)
        assertEquals("4.2299 ZEC", m.changeLabel)
        assertEquals("to the vault address", m.copy(changeZat = null).changeLabel)
        assertEquals("none", m.copy(changeOutputs = 0).changeLabel)
    }

    @Test
    fun waitingForSecondSigner() {
        val s = SigningSteps.of(SigningStage.WAITING_FOR_SIGNERS, approvals = 1, threshold = 2, builtBy = "Director")
        assertEquals(6, s.size)
        assertEquals(StepState.DONE, s[0].state)
        assertEquals(StepState.CURRENT, s[1].state)
        assertEquals("1 of 2 \u00b7 waiting for 1 more", s[1].detail)
        assertTrue(s.drop(2).all { it.state == StepState.PENDING })
    }

    @Test
    fun provingAndMined() {
        val p = SigningSteps.of(SigningStage.PROVING, 2, 2, "Director")
        assertEquals("Approved by 2 signers", p[1].title)
        assertEquals(listOf(StepState.DONE, StepState.DONE, StepState.DONE, StepState.CURRENT, StepState.PENDING, StepState.PENDING), p.map { it.state })
        val m = SigningSteps.of(SigningStage.MINED, 2, 2, "Director", minedHeight = 3_214_577)
        assertTrue(m.all { it.state == StepState.DONE })
        assertEquals("block 3214577", m.last().detail)
    }

    @Test
    fun readyWaitsForThePersonAndSentWaitsForABlock() {
        val r = SigningSteps.of(SigningStage.READY, 2, 2, "this phone")
        assertEquals(StepState.CURRENT, r[4].state)
        assertEquals("ready \u00b7 waiting for you", r[4].detail)
        assertTrue(r.take(4).all { it.state == StepState.DONE })
        val sent = SigningSteps.of(SigningStage.SENT, 2, 2, "this phone")
        assertEquals(StepState.DONE, sent[4].state)
        assertEquals("lightwalletd", sent[4].detail)
        assertEquals(StepState.CURRENT, sent[5].state)
    }

    @Test
    fun failureMarksTheStepInProgress() {
        val f = SigningSteps.of(SigningStage.BROADCASTING, 2, 2, "Director", failedReason = "lightwalletd refused: expired")
        assertEquals(StepState.FAILED, f[4].state)
        assertEquals("lightwalletd refused: expired", f[4].detail)
        assertEquals(StepState.PENDING, f[5].state)
    }
}
