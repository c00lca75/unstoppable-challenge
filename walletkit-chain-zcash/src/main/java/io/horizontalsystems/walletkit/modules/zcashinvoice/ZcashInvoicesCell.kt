package io.horizontalsystems.walletkit.modules.zcashinvoice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.designkit.theme.ComposeAppTheme
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.uiv3.components.BoxBordered
import io.horizontalsystems.walletkit.uiv3.components.cell.CellMiddleInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellPrimary
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightNavigation
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import io.horizontalsystems.walletkit.core.adapters.zcash.ZcashAdapter
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.marketkit.models.TokenType

/** The way into the merchant's invoices, on the ZEC balance screen. */
@Composable
fun ZcashInvoicesCell(wallet: Wallet, navigation: HSNavigation) {
    if (wallet.token.type != TokenType.Native) return
    remember(wallet) { App.adapterManager.getAdapterForWallet<ZcashAdapter>(wallet) } ?: return
    val updates by ZcashInvoiceStore.updates.collectAsState()
    val count = remember(wallet, updates) { ZcashInvoiceStore.invoices(wallet.account.id).size }

    BoxBordered(bottom = true) {
        CellPrimary(
            middle = {
                CellMiddleInfo(eyebrow = stringResource(R.string.ZcashInvoice_Title).hs)
            },
            right = {
                CellRightNavigation(
                    subtitle = count.takeIf { it > 0 }?.toString()?.hs(color = ComposeAppTheme.colors.leah)
                )
            },
            backgroundColor = ComposeAppTheme.colors.lawrence,
            onClick = { navigation.slideFromRight(ZcashInvoicesPage(wallet)) }
        )
    }
}
