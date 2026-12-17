package io.horizontalsystems.walletkit.chain.zcash

import cash.z.ecc.android.sdk.model.ZcashNetwork
import io.horizontalsystems.walletkit.BuildConfig

/**
 * The Zcash network the wallet runs on: mainnet, unless the app was built with
 * `-PzcashTestnet=true` (a separate app, see app/build.gradle.kts).
 */
object ZcashNetworkConfig {
    val network: ZcashNetwork = if (BuildConfig.ZCASH_TESTNET) ZcashNetwork.Testnet else ZcashNetwork.Mainnet
}
