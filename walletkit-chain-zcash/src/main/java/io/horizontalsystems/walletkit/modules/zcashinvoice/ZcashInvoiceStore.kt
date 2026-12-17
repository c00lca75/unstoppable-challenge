package io.horizontalsystems.walletkit.modules.zcashinvoice

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.horizontalsystems.walletkit.core.App
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * The invoices of each wallet account, on this device only. Nothing here leaves the phone: the
 * customer sees an address, an amount and a reference code, never the merchant's notes.
 */
object ZcashInvoiceStore {
    private const val PREFERENCES = "zcash_invoices"

    private val gson = Gson()
    private val listType = object : TypeToken<List<ZcashInvoice>>() {}.type
    private val changes = MutableStateFlow(0L)

    /** Ticks on every change, so screens re-read what they show. */
    val updates: StateFlow<Long> = changes.asStateFlow()

    private val preferences: SharedPreferences by lazy {
        App.instance.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    }

    /** The account's invoices, newest first. */
    @Synchronized
    fun invoices(accountId: String): List<ZcashInvoice> {
        val stored = preferences.getString(accountId, null) ?: return emptyList()
        return try {
            gson.fromJson<List<ZcashInvoice>>(stored, listType).sortedByDescending { it.createdAt }
        } catch (expected: Exception) {
            Timber.e(expected, "Unreadable invoices")
            emptyList()
        }
    }

    @Synchronized
    fun add(accountId: String, invoice: ZcashInvoice) {
        write(accountId, listOf(invoice) + invoices(accountId))
    }

    @Synchronized
    fun delete(accountId: String, reference: String) {
        write(accountId, invoices(accountId).filterNot { it.reference == reference })
    }

    /** Forgets the account's invoices, when the account is deleted. */
    @Synchronized
    fun clear(accountId: String) {
        preferences.edit().remove(accountId).apply()
        changes.value++
    }

    private fun write(accountId: String, invoices: List<ZcashInvoice>) {
        preferences.edit().putString(accountId, gson.toJson(invoices, listType)).apply()
        changes.value++
    }
}
