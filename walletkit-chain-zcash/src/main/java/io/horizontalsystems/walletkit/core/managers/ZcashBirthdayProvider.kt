package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.walletkit.chain.zcash.ZcashNetworkConfig
import android.content.Context
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.runBlocking

class ZcashBirthdayProvider(
    private val context: Context,
) {
    fun getLatestCheckpointBlockHeight(): Long {
        val walletBirthday = runBlocking {
            BlockHeight.ofLatestCheckpoint(context, ZcashNetworkConfig.network)
        }
        return walletBirthday.value
    }
}
