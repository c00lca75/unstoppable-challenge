package io.horizontalsystems.walletkit.modules.zcashinvoice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.horizontalsystems.walletkit.core.AdapterState
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.ViewModelUiState
import io.horizontalsystems.walletkit.core.adapters.zcash.ZcashAdapter
import io.horizontalsystems.walletkit.entities.Wallet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

data class InvoiceItem(val invoice: ZcashInvoice, val progress: InvoiceProgress)

data class ZcashInvoicesUiState(
    val items: List<InvoiceItem>,
    /** False while the wallet catches up: a payment may have arrived that it has not seen. */
    val synced: Boolean,
    /** Set once the invoice shown by the detail screen is gone. */
    val deleted: Boolean,
)

/**
 * The account's invoices and where each stands. Statuses are recomputed from the wallet's
 * received payments every few seconds and whenever an invoice is added or deleted.
 */
class ZcashInvoicesViewModel(
    private val wallet: Wallet,
    private val adapter: ZcashAdapter?,
    /** Only this invoice, for the detail screen; all of them when null. */
    private val reference: String?,
) : ViewModelUiState<ZcashInvoicesUiState>() {

    private val accountId = wallet.account.id
    private var items = listOf<InvoiceItem>()
    private var synced = false
    private var deleted = false

    init {
        viewModelScope.launch {
            ZcashInvoiceStore.updates.collectLatest {
                while (true) {
                    refresh()
                    delay(REFRESH_INTERVAL_MS)
                }
            }
        }
    }

    override fun createState() = ZcashInvoicesUiState(items, synced, deleted)

    fun onDelete() {
        val reference = reference ?: return
        deleted = true
        ZcashInvoiceStore.delete(accountId, reference)
    }

    private suspend fun refresh() {
        val (invoices, payments) = withContext(Dispatchers.IO) {
            val invoices = ZcashInvoiceStore.invoices(accountId)
                .filter { reference == null || it.reference == reference }
            invoices to received()
        }
        val tip = adapter?.tipHeight
        items = invoices.map { InvoiceItem(it, ZcashInvoices.progress(it, payments, tip)) }
        synced = adapter?.balanceState == AdapterState.Synced
        emitState()
    }

    private suspend fun received(): List<ReceivedPayment> = try {
        adapter?.receivedPayments().orEmpty()
    } catch (expected: Exception) {
        Timber.e(expected, "Received payments unavailable")
        emptyList()
    }

    class Factory(private val wallet: Wallet, private val reference: String?) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val adapter = App.adapterManager.getAdapterForWallet<ZcashAdapter>(wallet)
            return ZcashInvoicesViewModel(wallet, adapter, reference) as T
        }
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 5_000L
    }
}
