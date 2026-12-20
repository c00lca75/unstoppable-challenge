package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkErrorsTest {
    @Test
    fun rejectedBroadcastIsOneSentence() {
        // As lightwalletd answered on the emulator for a transaction built at a NU6.2 height.
        val raw = "lightwalletd rejected the transaction: failed to validate tx: WtxId(\"private\"), " +
            "error: transaction did not pass consensus validation: transaction uses an incorrect " +
            "consensus branch id (-25)"
        assertEquals(
            "The network refused this transaction, so nothing was spent. The node said: " +
                "transaction uses an incorrect consensus branch id. It was built for another " +
                "network upgrade; build the payment again after a sync.",
            NetworkErrors.broadcastRejected(raw),
        )
    }

    @Test
    fun otherErrorsAreLeftAlone() {
        assertNull(NetworkErrors.broadcastRejected("transport error"))
    }
}
