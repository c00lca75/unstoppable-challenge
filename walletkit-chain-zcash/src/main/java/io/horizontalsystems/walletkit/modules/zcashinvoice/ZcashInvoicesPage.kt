package io.horizontalsystems.walletkit.modules.zcashinvoice

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.designkit.theme.ComposeAppTheme
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.ui.compose.TranslatableString
import io.horizontalsystems.walletkit.ui.compose.components.CellUniversalLawrenceSection
import io.horizontalsystems.walletkit.ui.compose.components.HSpacer
import io.horizontalsystems.walletkit.ui.compose.components.InfoText
import io.horizontalsystems.walletkit.ui.compose.components.MenuItem
import io.horizontalsystems.walletkit.ui.compose.components.RowUniversal
import io.horizontalsystems.walletkit.ui.compose.components.TextImportantWarning
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_leah
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import kotlinx.serialization.Serializable

/** The merchant's invoices for the wallet's account, newest first. */
@Serializable
data class ZcashInvoicesPage(val wallet: Wallet) : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val viewModel: ZcashInvoicesViewModel = viewModel(
            key = "invoices-${wallet.account.id}",
            factory = ZcashInvoicesViewModel.Factory(wallet, null),
        )
        val uiState = viewModel.uiState

        HSScaffold(
            title = stringResource(R.string.ZcashInvoice_Title),
            onBack = { navigation.removeLastOrNull() },
            menuItems = listOf(
                MenuItem(
                    title = TranslatableString.ResString(R.string.ZcashInvoice_New),
                    icon = R.drawable.plus_24,
                    tint = ComposeAppTheme.colors.jacob,
                    onClick = { navigation.slideFromRight(ZcashNewInvoicePage(wallet)) },
                ),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                VSpacer(12.dp)
                if (!uiState.synced && uiState.items.isNotEmpty()) {
                    TextImportantWarning(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        text = stringResource(R.string.ZcashInvoice_NotSynced),
                    )
                    VSpacer(12.dp)
                }
                if (uiState.items.isNotEmpty()) {
                    CellUniversalLawrenceSection(uiState.items) { item ->
                        InvoiceRow(item) {
                            navigation.slideFromRight(ZcashInvoicePage(wallet, item.invoice.reference))
                        }
                    }
                }
                InfoText(text = stringResource(R.string.ZcashInvoice_Description, ZcashInvoices.CONFIRMATIONS))
            }
        }
    }
}

@Composable
private fun InvoiceRow(item: InvoiceItem, onClick: () -> Unit) {
    val invoice = item.invoice
    RowUniversal(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        onClick = onClick,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            body_leah(text = invoice.note.ifBlank { invoice.reference }, maxLines = 1)
            subhead2_grey(text = formatDate(invoice.createdAt), maxLines = 1)
        }
        HSpacer(16.dp)
        Column(horizontalAlignment = Alignment.End) {
            subhead2_leah(text = formatZec(invoice.amountZat), maxLines = 1)
            InvoiceStatusText(item.progress.status)
        }
    }
}
