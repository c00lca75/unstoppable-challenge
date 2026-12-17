package io.horizontalsystems.walletkit.modules.zcashinvoice

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.designkit.components.HSButton
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.ViewModelUiState
import io.horizontalsystems.walletkit.core.adapters.zcash.ZcashAdapter
import io.horizontalsystems.walletkit.entities.DataState
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.ui.compose.components.FormsInput
import io.horizontalsystems.walletkit.ui.compose.components.InfoText
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data class ZcashNewInvoicePage(val wallet: Wallet) : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val viewModel: ZcashNewInvoiceViewModel = viewModel(factory = ZcashNewInvoiceViewModel.Factory(wallet))
        val uiState = viewModel.uiState

        LaunchedEffect(uiState.created) {
            uiState.created?.let { reference ->
                navigation.removeLastOrNull()
                navigation.slideFromRight(ZcashInvoicePage(wallet, reference))
            }
        }

        HSScaffold(
            title = stringResource(R.string.ZcashInvoice_New),
            onBack = { navigation.removeLastOrNull() },
        ) {
            NewInvoiceForm(uiState, viewModel)
        }
    }
}

@Composable
private fun NewInvoiceForm(uiState: ZcashNewInvoiceUiState, viewModel: ZcashNewInvoiceViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        VSpacer(12.dp)
        FormsInput(
            modifier = Modifier.padding(horizontal = 16.dp),
            hint = stringResource(R.string.ZcashInvoice_AmountHint),
            singleLine = true,
            pasteEnabled = false,
            state = if (uiState.amountInvalid) {
                DataState.Error(Exception(stringResource(R.string.ZcashInvoice_AmountInvalid)))
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            onValueChange = viewModel::onEnterAmount,
        )
        VSpacer(12.dp)
        FormsInput(
            modifier = Modifier.padding(horizontal = 16.dp),
            hint = stringResource(R.string.ZcashInvoice_NoteHint),
            pasteEnabled = false,
            maxLength = ZcashNewInvoiceViewModel.NOTE_MAX_LENGTH,
            onValueChange = viewModel::onEnterNote,
        )
        InfoText(text = stringResource(R.string.ZcashInvoice_NewDescription))
        VSpacer(12.dp)
        HSButton(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            title = stringResource(R.string.Button_Create),
            enabled = uiState.canCreate,
            onClick = viewModel::onCreate,
        )
        VSpacer(32.dp)
    }
}

data class ZcashNewInvoiceUiState(
    val canCreate: Boolean,
    val amountInvalid: Boolean,
    /** The reference of the invoice just created. */
    val created: String?,
)

class ZcashNewInvoiceViewModel(
    private val wallet: Wallet,
    private val adapter: ZcashAdapter?,
) : ViewModelUiState<ZcashNewInvoiceUiState>() {

    private var amountText = ""
    private var note = ""
    private var creating = false
    private var created: String? = null

    override fun createState(): ZcashNewInvoiceUiState {
        val amount = ZcashInvoices.parseAmount(amountText)
        return ZcashNewInvoiceUiState(
            canCreate = amount != null && adapter != null && !creating,
            amountInvalid = amountText.isNotBlank() && amount == null,
            created = created,
        )
    }

    fun onEnterAmount(text: String) {
        amountText = text
        emitState()
    }

    fun onEnterNote(text: String) {
        note = text
    }

    fun onCreate() {
        val adapter = adapter
        val amountZat = ZcashInvoices.parseAmount(amountText)
        if (adapter == null || amountZat == null || creating) return
        creating = true
        emitState()
        viewModelScope.launch {
            // A fresh address for each invoice: customers who paid the same shop cannot match
            // their payments by address.
            val invoice = ZcashInvoice(
                reference = ZcashInvoices.newReference(),
                address = adapter.getFreshReceiveAddress(),
                amountZat = amountZat,
                note = note.trim(),
                createdAt = System.currentTimeMillis(),
            )
            ZcashInvoiceStore.add(wallet.account.id, invoice)
            created = invoice.reference
            emitState()
        }
    }

    class Factory(private val wallet: Wallet) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val adapter = App.adapterManager.getAdapterForWallet<ZcashAdapter>(wallet)
            return ZcashNewInvoiceViewModel(wallet, adapter) as T
        }
    }

    companion object {
        const val NOTE_MAX_LENGTH = 200
    }
}
