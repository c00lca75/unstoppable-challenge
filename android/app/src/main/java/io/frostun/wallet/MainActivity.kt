package io.frostun.wallet

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.graphics.Color
import android.net.Uri
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.content.res.ResourcesCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.button.MaterialButton
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.frostun.wallet.ui.ReviewScreen
import io.frostun.wallet.ui.SignerReviewMapping
import io.frostun.wallet.ui.FrostFormat
import io.frostun.wallet.ui.FrostSheet
import io.frostun.wallet.ui.FrostUi
import io.frostun.wallet.ui.ProgressScreen
import io.frostun.wallet.ui.SigningStage
import io.frostun.wallet.ui.SigningSteps
import uniffi.frost_core_prototype.PcztProposal
import uniffi.frost_core_prototype.Session
import uniffi.frost_core_prototype.Share
import uniffi.frost_core_prototype.Signer
import uniffi.frost_core_prototype.addressKind
import uniffi.frost_core_prototype.applySpendSignature
import uniffi.frost_core_prototype.chooseViewingMaterial
import uniffi.frost_core_prototype.defaultServer
import uniffi.frost_core_prototype.distributedRoomId
import uniffi.frost_core_prototype.distributedVaultView
import uniffi.frost_core_prototype.dkgRun
import uniffi.frost_core_prototype.fvkToUnifiedAddress
import uniffi.frost_core_prototype.parseZec
import uniffi.frost_core_prototype.proveAndExtract
import uniffi.frost_core_prototype.runDkg
import uniffi.frost_core_prototype.shareImport
import uniffi.frost_core_prototype.validateAddress
import uniffi.frost_core_prototype.walletBroadcast
import uniffi.frost_core_prototype.walletCreateDb
import uniffi.frost_core_prototype.walletHistory
import uniffi.frost_core_prototype.walletImportVault
import uniffi.frost_core_prototype.walletProposePczt
import uniffi.frost_core_prototype.walletServerInfo
import uniffi.frost_core_prototype.walletStatus
import uniffi.frost_core_prototype.walletSync
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import javax.crypto.Cipher

class MainActivity : AppCompatActivity() {
    private lateinit var store: WalletStore
    private lateinit var container: FrameLayout
    /** Layer above every screen for the in-app notice pill; render() never clears it. */
    private lateinit var noticeLayer: FrameLayout
    private var noticeView: TextView? = null
    private var nightAtCreate = true

    /** The scroll view of the tab page on screen, to keep its place across a theme change. */
    private var tabScroll: ScrollView? = null
    private val hideNotice = Runnable { dismissNotice() }
    private var overlay: View? = null
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private var pendingProposal: PcztProposal? = null
    private var syncing = false
    private var syncError: String? = null
    private var tvSync: TextView? = null
    private var dotSync: View? = null
    private var swipe: SwipeRefreshLayout? = null
    private var currentScreen = "welcome"
    private var lastSendAmount: Long = 0
    private var invoiceBack: () -> Unit = { showHistory() }
    private var lastSendTo: String = ""
    private var lastSendMemo: String = ""
    private var rateKzt: Double = 0.0
    private var rateUsd: Double = 0.0
    private var fiatCurrency: String = "kzt"
    private var lastTx: ByteArray? = null
    private var lastTxid: String? = null
    private var status: uniffi.frost_core_prototype.SyncStatus? = null

    /** Review-first signer state. In memory only; never persisted. */
    private var signerContext: SignerContext? = null
    private var pendingNewVault: NewVaultMaterial? = null

    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onBackupPicked(it) }
    }
    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let { saveTarget ->
            val text = pendingExportText
            pendingExportText = null
            if (text != null) {
                try {
                    contentResolver.openOutputStream(saveTarget)?.use { it.write(text.toByteArray()) }
                    toast("Encrypted backup saved")
                } catch (t: Throwable) {
                    toast("Save failed: ${t.message}")
                }
            }
        }
    }
    private var pendingExportText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.setProperty("jna.library.path", applicationInfo.nativeLibraryDir)
        // Screenshot protection in release builds only; debug builds stay
        // capturable so the test evidence can be collected.
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        noticeLayer = FrameLayout(this).apply {
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        store = WalletStore(this)
        BiometricGate.resetPromptState()
        try {
            store.load()
        } catch (t: Throwable) {
            toast(t.message ?: "Vault unavailable")
        }
        status = loadCachedStatus()
        L.load(this)
        fiatCurrency = prefs().getString(
            "fiat_currency",
            if (prefs().getBoolean("show_fiat", true)) "kzt" else "",
        ) ?: "kzt"
        if (fiatCurrency != "" && fiatCurrency != "kzt" && fiatCurrency != "usd") {
            fiatCurrency = "kzt"
        }
        container = FrameLayout(this).apply { setBackgroundColor(BG) }
        setContentView(FrameLayout(this).apply {
            addView(container, FrameLayout.LayoutParams(-1, -1))
            addView(noticeLayer, FrameLayout.LayoutParams(-1, -1))
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    overlay != null -> toast("Please wait — an operation is running")
                    currentScreen == "welcome" || currentScreen == "wallet" -> finish()
                    currentScreen == "review" -> showSend(restore = true)
                    currentScreen == "tx_detail" -> showHistory()
                    currentScreen == "invoice_result" -> invoiceBack()
                    currentScreen == "signer_review" -> confirmAbandonSignerRequest()
                    currentScreen == "sent" || currentScreen == "broadcast" || currentScreen == "progress" -> showDashboard()
                    currentScreen == "roles" -> showParticipants()
                    currentScreen == "how" -> if (store.hasWallet()) showSettings() else showWelcome()
                    currentScreen == "roster" -> {
                        RosterAdoptions.state.cancelPending()
                        showParticipants()
                    }
                    else -> showDashboard()
                }
            }
        })
        nightAtCreate = isNight()
        applySystemBars()
        // After a theme change the activity is recreated; return to Settings, and only there.
        if (savedInstanceState?.getString(KEY_SCREEN) == "settings" && store.hasWallet()) {
            showSettings()
            // Back where the Appearance row was tapped, not at the top.
            val y = savedInstanceState.getInt(KEY_SCROLL)
            tabScroll?.let { sv -> sv.post { sv.scrollTo(0, y) } }
        } else {
            showWelcome()
        }
        if (store.hasWallet()) refreshRate()
    }

    private fun isNight(config: Configuration = resources.configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Dark icons on the light theme's status and navigation bars, light icons on dark. */
    private fun applySystemBars() {
        val light = !isNight()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // uiMode is in configChanges, so a dark/light switch lands here instead of a
        // restart. The colour tokens are read once per activity: rebuild it.
        if (isNight(newConfig) != nightAtCreate) recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SCREEN, currentScreen)
        tabScroll?.let { outState.putInt(KEY_SCROLL, it.scrollY) }
    }

    /** Device-credential fallback on API 24–29 (see [BiometricGate]). */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (BiometricGate.onActivityResult(requestCode, resultCode)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onStop() {
        super.onStop()
        // Secrets are not kept in memory while the app is in the background.
        store.lockSecrets()
    }

    override fun onDestroy() {
        store.lockSecrets()
        SigningApprovals.state.clear()
        DeviceIdentity.clearInMemory()
        // Out-of-band roster confirmation is memory-only and must not survive
        // this activity/process.
        RosterAdoptions.state.reset()
        super.onDestroy()
    }

    // ---------- navigation ----------

    private fun render(v: View) {
        container.removeAllViews()
        container.addView(v)
    }

    private fun showWelcome() {
        currentScreen = "welcome"
        val has = store.hasWallet()
        val acc = store.account
        val localSignerCount = if (acc != null) {
            Roles.signerIds(acc.participants, acc.participantRoles, store.localShareIds()).size
        } else {
            0
        }
        val threshold = acc?.threshold ?: 2
        val holdsEnough = acc != null && localSignerCount >= threshold
        val n = acc?.participants?.size ?: 3
        render(page(back = false, title = "Frost Wallet") {
            addView(text(
                "A shared Zcash vault. Any $threshold of $n phones sign a payment together; no phone can alone.",
                15f, MUTED,
            ))
            addView(spacer(12))
            addView(TextView(this@MainActivity).apply {
                text = "Zcash testnet \u00b7 test funds only"
                textSize = 12f
                typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_medium)
                setTextColor(WARN)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setBackgroundResource(R.drawable.fw_chip)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            })
            addView(spacer(24))
            if (holdsEnough) {
                addView(noticeCard(R.drawable.fw_card_warning) {
                    addView(text(
                        "This phone holds $localSignerCount of ${acc!!.participants.size} signing shares " +
                            "(threshold $threshold), so it can authorize a payment alone. " +
                            "That is a demo setup, not a distributed vault.",
                        13f, TEXT,
                    ))
                })
                addView(spacer(16))
            }
            if (has) {
                addView(primary("Open vault") { showDashboard() })
                addView(spacer(28))
            }
            addView(sectionLabel(if (has) "Another vault" else "Start a vault"))
            addView(spacer(10))
            addView(optionRow(
                "Set up across phones",
                "Each phone makes its own share. The relay sees only ciphertext.",
            ) { showDistributed() })
            addView(optionRow(
                "Set up on this phone",
                "The key ceremony runs here. For trying the app.",
            ) { showCreate() })
            addView(spacer(16))
            addView(sectionLabel("Join or restore"))
            addView(spacer(10))
            addView(optionRow(
                "Join with a participant backup",
                "Import a share that was exported with a passphrase.",
            ) { openBackup.launch(arrayOf("application/json", "text/plain", "*/*")) })
            addView(optionRow(
                "Restore view-only",
                "Balance and history from the viewing key. Cannot sign.",
            ) { showRestore() })
            addView(spacer(6))
            addView(inlineAction("How it works", "How Frost Wallet works") { showHowItWorks() }.apply {
                setPadding(0, dp(10), dp(12), dp(10))
            })
            addView(spacer(18))
            addView(text("Server ${store.account?.server ?: DEFAULT_SERVER}", 12f, MUTED, mono = true))
        })
    }

    /** A tappable card row: title, one line of detail, chevron. */
    private fun optionRow(title: String, detail: String, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.fw_card)
            setPadding(dp(16), dp(14), dp(12), dp(14))
            clipToOutline = true
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            foreground = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, ripple.resourceId)
            contentDescription = "$title. $detail"
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 15f, TEXT, bold = true))
                addView(spacer(2))
                addView(text(detail, 13f, MUTED))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.fw_back_24)
                rotation = 180f
                imageTintList = android.content.res.ColorStateList.valueOf(MUTED)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { leftMargin = dp(8) })
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

    // ---------- state cache, sync UX, friendly errors ----------

    private fun prefs() = getSharedPreferences("zkf_wallet", MODE_PRIVATE)

    private fun saveStatus(st: uniffi.frost_core_prototype.SyncStatus) {
        prefs().edit()
            .putInt("st_tip", st.chainTip.toInt())
            .putInt("st_scanned", st.scanned.toInt())
            .putLong("st_total", st.balanceZat.toLong())
            .putLong("st_spendable", st.spendableZat.toLong())
            .putLong("st_pending", st.pendingZat.toLong())
            .putBoolean("st_synced", st.synced)
            .putLong("st_time", System.currentTimeMillis())
            .apply()
    }

    private fun loadCachedStatus(): uniffi.frost_core_prototype.SyncStatus? {
        val p = prefs()
        if (!p.contains("st_time")) return null
        return uniffi.frost_core_prototype.SyncStatus(
            p.getInt("st_tip", 0).toUInt(),
            p.getInt("st_scanned", 0).toUInt(),
            p.getLong("st_total", 0).toULong(),
            p.getLong("st_spendable", 0).toULong(),
            p.getLong("st_pending", 0).toULong(),
            p.getBoolean("st_synced", false),
        )
    }

    private fun agoText(): String {
        val ms = System.currentTimeMillis() - prefs().getLong("st_time", 0)
        if (ms <= 0) return L.t("just_now")
        val min = ms / 60_000
        return when {
            min < 1 -> L.t("just_now")
            min < 60 -> "$min ${L.t("min_ago")}"
            else -> "${min / 60} ${L.t("h_ago")}"
        }
    }

    private fun syncStatusText(st: uniffi.frost_core_prototype.SyncStatus?): String {
        val block = st?.scanned ?: 0u
        return when {
            syncing -> "${L.t("block")} $block · ${L.t("syncing").lowercase()}"
            syncError != null -> L.t("sync_error")
            st == null -> L.t("not_synced")
            st.synced -> "${L.t("block")} $block · ${L.t("synced").lowercase()} ${agoText()}"
            else -> "${L.t("block")} $block · ${L.t("scanning").lowercase()}"
        }
    }

    private fun updateSyncText() {
        val tv = tvSync ?: return
        val st = status
        val msg: String
        var color = MUTED
        msg = syncStatusText(st)
        when {
            syncing -> Unit
            syncError != null -> color = DANGER
            st?.synced == true -> color = GREEN
        }
        tv.text = msg
        tv.setTextColor(color)
        dotSync?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                when {
                    syncing -> ACCENT
                    syncError != null -> DANGER
                    status?.synced == true -> GREEN
                    else -> MUTED
                },
            )
        }
    }

    private fun syncQuiet(force: Boolean = false) {
        val acc = store.account ?: return
        if (syncing) {
            swipe?.isRefreshing = false
            return
        }
        if (!force && lastSyncAge() < 120_000) return
        syncing = true
        updateSyncText()
        io.execute {
            try {
                if (!acc.imported || acc.unifiedAddress.isEmpty()) {
                    val va = walletImportVault(store.dbPath, acc.fvkHex, "Frost Wallet", acc.server)
                    store.saveAccount(
                        acc.copy(
                            unifiedAddress = va.unifiedAddress,
                            birthday = va.birthdayHeight.toInt(),
                            imported = true,
                        ),
                    )
                }
                val st = walletSync(store.dbPath, acc.server)
                main.post {
                    syncing = false
                    syncError = null
                    status = st
                    saveStatus(st)
                    afterSync()
                }
            } catch (t: Throwable) {
                main.post {
                    syncing = false
                    syncError = humanError(t)
                    afterSync()
                }
            }
        }
    }

    private fun lastSyncAge(): Long = System.currentTimeMillis() - prefs().getLong("st_time", 0)

    private fun afterSync() {
        swipe?.isRefreshing = false
        updateSyncText()
        when (currentScreen) {
            "wallet" -> showDashboard(autoSync = false)
            "history" -> showHistory()
        }
    }


    private fun humanError(t: Throwable): String {
        val raw = errText(t)
        val spending = prefs().getLong("st_total", 0) > prefs().getLong("st_spendable", 0)
        return when {
            raw.contains("Insufficient balance") && spending ->
                "Not enough spendable funds yet. Received notes need confirmations before they can be spent."
            raw.contains("Insufficient balance") ->
                "Not enough funds for this amount and fee."
            raw.contains("PCZT has no spend") ->
                "This transaction does not use the vault's funds. Sync again and retry."
            raw.contains("Must scan blocks first") ->
                "The wallet needs a few more blocks after its birthday. Sync again in a minute."
            raw.contains("transport error") || raw.contains("Connection refused") || raw.contains("timed out") ->
                "Cannot reach the server. Check the connection and retry."
            raw.contains("relay timeout") ->
                "Another participant did not respond in time. Start every phone again within a minute of each other."
            raw.contains("Vault shares are locked") ->
                "Confirm it's you with the device lock first."
            raw.contains("is not available in this build") ->
                raw
            raw.contains("room-key authentication") ->
                "Wrong room passphrase for this ceremony."
            raw.contains("decryption failed") ->
                "The other device used a different room passphrase."
            NetworkErrors.broadcastRejected(raw) != null ->
                NetworkErrors.broadcastRejected(raw)!!
            raw.contains("Invalid testnet address") || raw.contains("invalid testnet address") ->
                "That is not a valid Zcash testnet address."
            else -> raw
        }
    }

    // ---------- pending transactions ----------

    private fun addPendingTx(txid: String, amountZat: Long, to: String, memo: String = "") {
        val arr = try {
            org.json.JSONArray(prefs().getString("pending_tx", "[]"))
        } catch (_: Throwable) { org.json.JSONArray() }
        arr.put(org.json.JSONObject().apply {
            put("txid", txid)
            put("amount", amountZat)
            put("to", to)
            put("memo", memo)
            put("time", System.currentTimeMillis())
        })
        prefs().edit().putString("pending_tx", arr.toString()).apply()
    }

    private fun pendingTxs(): List<org.json.JSONObject> = try {
        val arr = org.json.JSONArray(prefs().getString("pending_tx", "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it) }
    } catch (_: Throwable) { emptyList() }

    private fun clearPending(txid: String) {
        val arr = try {
            org.json.JSONArray(prefs().getString("pending_tx", "[]"))
        } catch (_: Throwable) { return }
        val out = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("txid") != txid) out.put(o)
        }
        prefs().edit().putString("pending_tx", out.toString()).apply()
    }

    private fun shortTxid(txid: String): String =
        if (txid.length <= 18) txid else "${txid.take(10)}…${txid.takeLast(6)}"

    private fun dangerOutline(label: String, onClick: () -> Unit): View =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            textSize = 14f
            typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_semibold)
            setTextColor(DANGER)
            isAllCaps = false
            strokeWidth = dp(1)
            strokeColor = android.content.res.ColorStateList.valueOf(DANGER)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
            cornerRadius = dp(26)
            insetTop = 0
            insetBottom = 0
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52),
            )
        }

    private fun showDashboard(autoSync: Boolean = true) {
        val acc = store.account
        if (acc == null) { showWelcome(); return }
        refreshRate()
        val local = store.localShareIds()
        val st = status ?: loadCachedStatus()
        render(navPage("wallet", L.t("wallet"), onRefresh = { syncQuiet(force = true) }) {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(ledgerChip(
                    if (acc.distributed) {
                        L.t("testnet") + " · " + L.t("distributed").lowercase()
                    } else {
                        L.t("testnet")
                    },
                ))
                addView(View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                addView(text(
                    if (local.isNotEmpty() && Roles.signerIds(acc.participants, acc.participantRoles, local).isEmpty()) {
                        "Auditor · view-only"
                    } else if (local.isNotEmpty()) {
                        "${L.t("signers")}: " +
                            "${Roles.signerIds(acc.participants, acc.participantRoles, local).size} ${L.t("on_device")}"
                    } else {
                        L.t("watch_only")
                    },
                    12f, MUTED,
                ))
            })
            deviceShareWarning()?.let { warning ->
                addView(spacer(10))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.fw_card_warning)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    addView(text(warning, 13f, TEXT))
                })
            }
            addView(spacer(26))
            addView(sectionLabel(L.t("balance")))
            addView(spacer(6))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                val amount = if (st != null) zec(st.balanceZat.toLong()).removeSuffix(" ZEC") else "—"
                addView(text(amount, 40f, TEXT, mono = true).apply { setLineSpacing(0f, 1f) })
                addView(text(" ZEC", 16f, MUTED, mono = true).apply {
                    setPadding(0, 0, 0, dp(7))
                })
            })
            addView(spacer(6))
            addView(LedgerRibbonView(this@MainActivity), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(12),
            ))
            addView(spacer(10))
            tvSync = text(
                syncStatusText(st), 12f,
                when {
                    syncing -> ACCENT
                    syncError != null -> DANGER
                    st?.synced == true -> GREEN
                    else -> MUTED
                },
                mono = true,
            )
            addView(tvSync)
            val confirming = if (st != null) st.balanceZat.toLong() - st.spendableZat.toLong() else 0L
            if (confirming > 0) {
                addView(spacer(6))
                addView(text(
                    "${L.t("available")} ${zec(st!!.spendableZat.toLong())} · ${zec(confirming)} ${L.t("confirming")}",
                    12f, WARN, mono = true,
                ))
            }
            val tenge = if (st != null) fiatText(st.balanceZat.toLong()) else null
            if (tenge != null) {
                addView(spacer(4))
                addView(text(tenge, 13f, MUTED, mono = true))
            }
            addView(spacer(26))
            addView(rule())
            addView(spacer(16))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(bonePrimary(L.t("send"), R.drawable.arrow_out_24) { showSend() },
                    LinearLayout.LayoutParams(0, dp(52), 1f))
                addView(View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(10), 1)
                })
                addView(secondary(L.t("receive"), R.drawable.arrow_in_24) { showReceive() },
                    LinearLayout.LayoutParams(0, dp(52), 1f))
            })
            addView(spacer(10))
            addView(secondary(L.t("invoice")) { showInvoice() })
            addView(spacer(26))
            addView(rule())
            addView(spacer(16))
            val hasAddress = acc.unifiedAddress.isNotEmpty()
            addView(rowBetween(
                sectionLabel(L.t("address")),
                if (hasAddress) {
                    inlineAction(L.t("copy"), "Copy address") { copy(acc.unifiedAddress) }
                } else {
                    inlineAction(L.t("sync_now"), "Sync to get the vault address") { doSync() }
                },
            ))
            addView(spacer(8))
            if (hasAddress) {
                // Whole address, first and last 6 characters strong (design: addresses are never cut).
                addView(FrostUi.addressText(this@MainActivity, acc.unifiedAddress).apply {
                    setTextIsSelectable(false)
                    setOnClickListener { showAddress(acc.unifiedAddress) }
                })
            } else {
                // Offline vault: the address needs the server once (wallet import), so say so.
                addView(text(L.t("address_pending_body"), 14f, MUTED))
            }
            addView(spacer(26))
            addView(rule())
            addView(spacer(16))
            addView(rowBetween(
                sectionLabel("${L.t("signers")} · ${acc.threshold} of ${acc.participants.size}"),
                text(
                    if (local.isEmpty()) L.t("watch_only")
                    else "${local.first()} ${L.t("local")}",
                    12f, MUTED, mono = local.isNotEmpty(),
                ),
            ))
            addView(spacer(12))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                acc.participants.forEach { id ->
                    val isLocal = local.contains(id)
                    val col = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                    }
                    col.addView(TextView(this@MainActivity).apply {
                        text = id
                        textSize = 13f
                        gravity = Gravity.CENTER
                        typeface = FrostUi.mono(this@MainActivity)
                        setTextColor(if (isLocal) INK else MUTED)
                        contentDescription = "Participant $id, ${roleFor(id)}, ${if (isLocal) L.t("local") else L.t("remote")}"
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            if (isLocal) {
                                setColor(BONE)
                            } else {
                                setColor(Color.TRANSPARENT)
                                setStroke(dp(1), BORDER)
                            }
                        }
                    }, LinearLayout.LayoutParams(dp(40), dp(40)))
                    col.addView(text(
                        roleFor(id),
                        12f, if (isLocal) TEXT else MUTED,
                    ).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(6), 0, 0)
                    })
                    addView(col, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ))
                }
            })
            val localAuditors = Roles.auditorIds(acc.participants, acc.participantRoles, local)
            if (localAuditors.isNotEmpty()) {
                addView(spacer(8))
                addView(text(
                    "Auditor ${localAuditors.joinToString(", ")} is view-only on this device. " +
                        "Roles are application policy; any ${acc.threshold} shares can still sign.",
                    12f, MUTED,
                ))
            }
            addView(spacer(18))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(secondary(L.t("participants")) { showParticipants() },
                    LinearLayout.LayoutParams(0, dp(52), 1f))
                addView(View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(10), 1)
                })
                addView(secondary(L.t("signing")) { showSigning() },
                    LinearLayout.LayoutParams(0, dp(52), 1f))
            })
            addView(spacer(26))
            addView(rule())
            addView(spacer(12))
            addView(text("Frost Wallet · shared vault · testnet only", 12f, MUTED))
            addView(spacer(8))
        })
        if (autoSync && !syncing && syncError == null && (st == null || lastSyncAge() > 120_000)) {
            syncQuiet()
        }
    }

    private fun showCreate() {
        currentScreen = "create"
        val shareNote = text("", 13f, TEXT)
        val cosigner = CheckBox(this).apply {
            text = "Keep a second share on this phone (development only)"
            isChecked = false
            setTextColor(TEXT)
            textSize = 14f
            typeface = sans(false)
            buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        val updateNote: () -> Unit = {
            shareNote.text = if (cosigner.isChecked) {
                "This phone will keep 2 of the 3 shares, so it signs alone. The third share is " +
                    "discarded. A demo shortcut, not a shared vault."
            } else {
                "This phone keeps one share; the other two are discarded. A vault made this way " +
                    "receives and shows its balance, but no one can sign a payment from it. For a " +
                    "vault that signs, set up across phones."
            }
        }
        cosigner.setOnCheckedChangeListener { _, _ -> updateNote() }
        updateNote()
        render(page(title = "Set up on this phone") {
            addView(text(
                "A 2-of-3 FROST key ceremony (RedPallas) runs here, in Rust. It makes three shares " +
                    "bound to one Orchard key.",
                14f, MUTED,
            ))
            addView(spacer(18))
            addView(noticeCard(R.drawable.fw_card) {
                listOf(
                    "Key ceremony: 3 participants, any 2 sign",
                    "Viewing key and address from the group key",
                    "View-only wallet opened on testnet lightwalletd",
                    "This phone's share sealed with the device lock",
                ).forEachIndexed { i, step ->
                    if (i > 0) addView(spacer(10))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(text("${i + 1}", 13f, MUTED, mono = true), LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT))
                        addView(text(step, 14f, TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    })
                }
            })
            addView(spacer(14))
            addView(noticeCard(R.drawable.fw_card_warning) { addView(shareNote) })
            addView(spacer(14))
            addView(cosigner)
            addView(spacer(22))
            addView(primary("Create vault") {
                if (store.hasWallet()) {
                    FrostSheet(this@MainActivity)
                        .setTitle("Replace existing vault?")
                        .setMessage("This device already holds a vault. Creating a new one permanently removes the local shares and database. Export a backup first if needed.")
                        .setDestructiveButton("Replace") { _, _ ->
                            requireUserAuth("Replace the existing vault") {
                                store.forgetAll()
                                createVault(cosigner.isChecked)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    createVault(cosigner.isChecked)
                }
            })
            addView(spacer(10))
            addView(secondary("Set up across phones instead") { showDistributed() })
        })
    }

    private fun createVault(keepCosigner: Boolean) {
        status = null
        syncError = null
        busy("Running DKG ceremony (Rust)…") {
            walletCreateDb(store.dbPath)
            val shares = runDkg(listOf(1.toUShort(), 2.toUShort(), 3.toUShort()))
            val view = chooseViewingMaterial(shares[0].groupKeyHex())

            var ua = ""
            var addr = view.orchardAddressHex
            var birthday = 0
            var imported = false
            try {
                val va = walletImportVault(store.dbPath, view.fvkHex, "Frost Wallet", DEFAULT_SERVER)
                ua = va.unifiedAddress
                addr = va.orchardAddressHex
                birthday = va.birthdayHeight.toInt()
                imported = true
            } catch (_: Throwable) {
                // Offline: keep the vault; import retries on next sync.
            }

            val material = NewVaultMaterial(
                shares = shares,
                participants = listOf("01", "02", "03"),
                threshold = 2,
                fvkHex = view.fvkHex,
                unifiedAddress = ua,
                orchardAddressHex = addr,
                birthday = birthday,
                imported = imported,
                distributed = false,
                room = "",
                primaryId = "01",
                extraId = if (keepCosigner) "02" else null,
            )
            main.post {
                hideBusy()
                // The share is sealed only after a successful device auth; the
                // DKG result stays in memory if the user cancels, so creation
                // can be retried without re-running the ceremony.
                commitNewVault(material)
            }
        }
    }

    private data class NewVaultMaterial(
        val shares: List<Share>,
        val participants: List<String>,
        val threshold: Int,
        val fvkHex: String,
        val unifiedAddress: String,
        val orchardAddressHex: String,
        val birthday: Int,
        val imported: Boolean,
        val distributed: Boolean,
        val room: String,
        val primaryId: String,
        val extraId: String? = null,
    )

    /**
     * Persist a freshly created/joined vault. The wrap secret (and therefore
     * every share) is sealed with an auth-bound Keystore key on API 30+, or
     * with the documented legacy seal + app-level biometric gate on API 24–29.
     */
    private fun commitNewVault(material: NewVaultMaterial) {
        pendingNewVault = material
        authorizeNewSeal(
            reason = "Store the new vault share",
            onReady = { cipher ->
                busy("Sealing the new share…") {
                    try {
                        walletCreateDb(store.dbPath)
                        if (store.sealMode() == WalletStore.SealMode.NONE) store.adoptNewWrap(cipher)
                        store.saveShare(material.primaryId, material.shares[0])
                        if (material.extraId != null) {
                            store.saveShare(material.extraId, material.shares[1])
                        }
                        store.saveAccount(
                            VaultAccount(
                                fvkHex = material.fvkHex,
                                unifiedAddress = material.unifiedAddress,
                                orchardAddressHex = material.orchardAddressHex,
                                participants = material.participants,
                                threshold = material.threshold,
                                birthday = material.birthday,
                                server = DEFAULT_SERVER,
                                accountId = "",
                                imported = material.imported,
                                distributed = material.distributed,
                                room = material.room,
                                participantRoles = Roles.defaultRoles(material.participants),
                            ),
                        )
                        store.appendAudit(
                            localActor(),
                            "vault_create",
                            "-",
                            "participants=${material.participants.joinToString(",")};" +
                                "threshold=${material.threshold};distributed=${material.distributed}",
                        )
                        store.lockSecrets()
                        pendingNewVault = null
                        main.post {
                            hideBusy()
                            toast(
                                if (material.distributed) {
                                    "Joined ${material.threshold}-of-${material.participants.size} vault as participant ${material.primaryId}"
                                } else {
                                    "Vault created"
                                },
                            )
                            showDashboard()
                            doSync()
                        }
                    } catch (t: Throwable) {
                        store.lockSecrets()
                        main.post { hideBusy(); showError("Could not save the vault", t) }
                    }
                }
            },
            onFailed = { offerRetryNewVault(material) },
        )
    }

    private fun offerRetryNewVault(material: NewVaultMaterial) {
        if (pendingNewVault !== material) return
        if (AuthSealer.supported() && BiometricGate.availability(this, crypto = true) != BiometricGate.Availability.READY) {
            // Device lock cannot be used now: save explicitly with legacy sealing.
            FrostSheet(this@MainActivity)
                .setTitle("Device lock unavailable")
                .setMessage(
                    "The new share could not be sealed with your device lock. " +
                        "You can retry, or save with the legacy app seal (weaker: the " +
                        "share is protected only by the app Keystore, not by your screen lock).",
                )
                .setPositiveButton("Retry") { _, _ -> commitNewVault(material) }
                .setNegativeButton("Save with legacy seal") { _, _ ->
                    saveNewVaultLegacy(material)
                }
                .setNeutralButton("Discard") { _, _ -> pendingNewVault = null }
                .show()
            return
        }
        FrostSheet(this@MainActivity)
            .setTitle("Vault not saved")
            .setMessage(
                "The share was not sealed because authorization did not complete. " +
                    "The DKG result is still in memory. Nothing was written to disk.",
            )
            .setPositiveButton("Retry authorization") { _, _ -> commitNewVault(material) }
            .setNegativeButton("Save with legacy seal") { _, _ -> saveNewVaultLegacy(material) }
            .setNeutralButton("Discard") { _, _ -> pendingNewVault = null }
            .show()
    }

    private fun saveNewVaultLegacy(material: NewVaultMaterial) {
        // Same path as commitNewVault but with the explicit legacy decision.
        busy("Sealing the new share (legacy)…") {
            try {
                walletCreateDb(store.dbPath)
                if (store.sealMode() == WalletStore.SealMode.NONE) store.adoptNewWrap(null)
                store.saveShare(material.primaryId, material.shares[0])
                if (material.extraId != null) store.saveShare(material.extraId, material.shares[1])
                store.saveAccount(
                    VaultAccount(
                        fvkHex = material.fvkHex,
                        unifiedAddress = material.unifiedAddress,
                        orchardAddressHex = material.orchardAddressHex,
                        participants = material.participants,
                        threshold = material.threshold,
                        birthday = material.birthday,
                        server = DEFAULT_SERVER,
                        accountId = "",
                        imported = material.imported,
                        distributed = material.distributed,
                        room = material.room,
                        participantRoles = Roles.defaultRoles(material.participants),
                    ),
                )
                store.appendAudit(
                    localActor(),
                    "vault_create",
                    "-",
                    "participants=${material.participants.joinToString(",")};" +
                        "threshold=${material.threshold};seal=legacy",
                )
                store.lockSecrets()
                pendingNewVault = null
                main.post {
                    hideBusy()
                    toast("Vault created (legacy seal)")
                    showDashboard()
                    doSync()
                }
            } catch (t: Throwable) {
                store.lockSecrets()
                main.post { hideBusy(); showError("Could not save the vault", t) }
            }
        }
    }

    private fun showRestore() {
        currentScreen = "restore"
        val fvk = input("96-byte key in hex", mono = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            contentDescription = "Full viewing key"
        }
        val count = text("0 / $FVK_HEX_CHARS", 12f, MUTED, mono = true)
        val reasonLine = text("", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var restoreButton: View? = null
        fun keyHex(): String = fvk.text.toString().filterNot { it.isWhitespace() }
        fun blockedReason(): String? {
            val h = keyHex()
            return when {
                h.isEmpty() -> "Paste the vault's full viewing key"
                !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> "The key has characters that are not hex"
                h.length != FVK_HEX_CHARS -> "The key is ${h.length} of $FVK_HEX_CHARS hex characters"
                else -> null
            }
        }
        val update: () -> Unit = {
            count.text = "${keyHex().length} / $FVK_HEX_CHARS"
            val reason = blockedReason()
            reasonLine.text = reason ?: ""
            reasonLine.visibility = if (reason == null) View.GONE else View.VISIBLE
            restoreButton?.isEnabled = reason == null
        }
        onEdit(fvk, onChange = update)
        render(page(title = "Restore view-only") {
            addView(text(
                "Restore the vault's Orchard full viewing key. This phone will see the balance and " +
                    "history; sending still needs the threshold of signing shares.",
                14f, MUTED,
            ))
            addView(spacer(20))
            addView(rowBetween(
                sectionLabel("Full viewing key"),
                inlineAction(L.t("paste"), "Paste the full viewing key") {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                    if (clip.isNotBlank()) fvk.setText(clip.trim())
                },
            ))
            addView(spacer(8))
            addView(fvk)
            addView(spacer(6))
            addView(count)
            addView(spacer(22))
            addView(reasonLine)
            addView(spacer(8))
            restoreButton = primary("Restore view-only") {
                if (blockedReason() != null) { update(); return@primary }
                val hex = keyHex()
                val server = store.account?.server ?: DEFAULT_SERVER
                val run: () -> Unit = {
                    status = null
                    syncError = null
                    busy("Importing view key…") {
                        try {
                            walletCreateDb(store.dbPath)
                            val va = walletImportVault(store.dbPath, hex, "Restored Vault", server)
                            store.saveAccount(
                                VaultAccount(
                                    fvkHex = hex,
                                    unifiedAddress = va.unifiedAddress,
                                    orchardAddressHex = va.orchardAddressHex,
                                    participants = listOf("01", "02", "03"),
                                    threshold = 2,
                                    birthday = va.birthdayHeight.toInt(),
                                    server = server,
                                    accountId = "",
                                    imported = true,
                                ),
                            )
                            main.post { hideBusy(); toast("View-only vault restored"); showDashboard(); doSync() }
                        } catch (t: Throwable) {
                            main.post { hideBusy(); showError("Restore failed", t) { showRestore() } }
                        }
                    }
                }
                if (store.hasWallet()) {
                    FrostSheet(this@MainActivity)
                        .setTitle("Replace existing vault?")
                        .setMessage("Restoring replaces the local vault, shares and database on this device. Export a participant backup first if you may need to sign with the old vault.")
                        .setDestructiveButton("Replace") { _, _ ->
                            requireUserAuth("Replace the existing vault") {
                                store.forgetAll()
                                run()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    run()
                }
            }
            addView(restoreButton)
        })
        update()
    }

    private fun onBackupPicked(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (t: Throwable) { null }
        if (text == null) { toast("Cannot read file"); return }
        val pass = input("Backup passphrase", password = true)
        FrostSheet(this)
            .setTitle("Import participant backup")
            .setMessage(
                "Enter the passphrase used when this backup was exported. " +
                    "Importing a share is a secret operation and will ask for the device lock.",
            )
            .setView(pass)
            .setPositiveButton("Import") { _, _ ->
                val passphrase = pass.text.toString()
                val start: (Cipher?) -> Unit = { cipher ->
                    importPackageWithAuth(text, passphrase, cipher)
                }
                if (store.sealMode() == WalletStore.SealMode.NONE) {
                    authorizeNewSeal("Import participant share", onReady = start, onFailed = {})
                } else {
                    authorizeSecrets("Import participant share") { start(null) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importPackageWithAuth(text: String, passphrase: String, newWrapCipher: Cipher?) {
        busy("Decrypting share (Argon2id)…") {
            try {
                val participant = try {
                    org.json.JSONObject(text).optString("participant")
                } catch (_: Throwable) {
                    ""
                }
                store.importPackage(text, passphrase, newWrapCipher)
                val acc = store.account ?: error("No vault after import")
                try {
                    walletCreateDb(store.dbPath)
                    walletImportVault(store.dbPath, acc.fvkHex, "Frost Wallet", acc.server)
                } catch (_: Throwable) { }
                store.appendAudit(localActor(), "share_import", "-", "participant=$participant")
                store.lockSecrets()
                main.post { hideBusy(); toast("Vault imported"); showDashboard(); doSync() }
            } catch (t: Throwable) {
                store.lockSecrets()
                main.post { hideBusy(); showError("Import failed", t) }
            }
        }
    }

    private fun showReceive() {
        currentScreen = "receive"
        val acc = store.account ?: return
        render(page(title = L.t("receive")) {
            if (acc.unifiedAddress.isEmpty()) {
                addView(addressPending())
                return@page
            }
            addView(text("Payments to this address go to the shared vault.", 14f, MUTED))
            addView(spacer(20))
            qrTile(acc.unifiedAddress, "QR code of the vault address")?.let { addView(it) }
            addView(spacer(22))
            addView(rowBetween(
                sectionLabel("Unified address \u00b7 shielded"),
                inlineAction(L.t("copy"), "Copy address") { copy(acc.unifiedAddress) },
            ))
            addView(spacer(8))
            addView(FrostUi.addressText(this@MainActivity, acc.unifiedAddress))
            addView(spacer(22))
            addView(primary(L.t("share")) { shareText(acc.unifiedAddress) })
            addView(spacer(10))
            addView(secondary("Request an amount") { showInvoice() })
            addView(spacer(20))
            addView(noticeCard(R.drawable.fw_card_warning) {
                addView(text(
                    "Testnet only. Send tZEC from a faucet or another testnet wallet, then sync.",
                    13f, TEXT,
                ))
            })
            if (acc.orchardAddressHex.isNotBlank()) {
                addView(spacer(12))
                addView(noticeCard(R.drawable.fw_card_muted) {
                    addView(text("Raw Orchard receiver", 12f, MUTED))
                    addView(spacer(4))
                    addView(text(acc.orchardAddressHex, 12f, MUTED, mono = true))
                })
            }
        })
    }

    /** QR on a white tile with a quiet zone, so it scans on the dark theme. */
    private fun qrTile(content: String, description: String): View? {
        val qr = qrBitmap(content) ?: return null
        return FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(ImageView(this@MainActivity).apply {
                setImageBitmap(qr)
                contentDescription = description
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, FrameLayout.LayoutParams(dp(236), dp(236)))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
    }

    /**
     * Receive and Invoice before the vault has an address: a vault made offline
     * gets its unified address on the first sync, so there is nothing to show,
     * copy or share yet.
     */
    private fun addressPending(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(noticeCard(R.drawable.fw_card_muted) {
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(text(L.t("address_pending"), 17f, TEXT, bold = true))
            addView(spacer(6))
            addView(text(L.t("address_pending_body"), 14f, MUTED))
        })
        addView(spacer(20))
        addView(primary(L.t("sync_now")) { doSync() })
        addView(spacer(20))
        addView(noticeCard(R.drawable.fw_card_warning) {
            addView(text(
                "Testnet only. Send tZEC from a faucet or another testnet wallet, then sync.",
                13f, TEXT,
            ))
        })
    }

    /** A padded card on one of the fw_card_* backgrounds. */
    private fun noticeCard(background: Int, body: LinearLayout.() -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(background)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            body()
        }

    /** The big amount field: Geist Mono 30 sp with the ZEC unit, in one fw_field. */
    private fun amountField(): Pair<EditText, View> {
        val field = input("0", mono = true).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 30f
            contentDescription = "Amount in ZEC"
            background = null
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.fw_field)
            addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text("ZEC", 18f, MUTED, mono = true).apply { setPadding(0, 0, dp(16), 0) })
        }
        return field to box
    }

    /** Calls [onChange] after every edit of any of [fields]. */
    private fun onEdit(vararg fields: EditText, onChange: () -> Unit) {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { onChange() }
            override fun afterTextChanged(s: Editable?) {}
        }
        fields.forEach { it.addTextChangedListener(watcher) }
    }

    /**
     * Display label for a participant, from the account's role policy.
     * Unknown/legacy accounts fall back to [Roles] defaults.
     */
    /**
     * Address passed to the signer inspector. The FFI field is named
     * `vaultAddressHex` and PCZT outputs carry raw Orchard receivers, so prefer
     * the raw hex form and fall back to the unified address.
     */
    /**
     * The key the core inspects a PCZT with: the whole full viewing key when this
     * phone has it, so outputs (recipient, amount, memo) can be read back with the
     * vault's OVKs; a builder PCZT carries nothing else to read them with.
     */
    private fun inspectionKey(acc: VaultAccount?): String {
        val fvk = acc?.fvkHex.orEmpty()
        return if (fvk.length == 192) fvk else fvk.take(64)
    }

    private fun vaultAddressForInspection(acc: VaultAccount?): String =
        acc?.orchardAddressHex?.takeIf { it.isNotBlank() }
            ?: acc?.unifiedAddress.orEmpty()

    /**
     * Honest warning when this device alone reaches the signing threshold.
     * Roles and "distributed" labels do not change this fact.
     */
    private fun deviceShareWarning(): String? {
        val acc = store.account ?: return null
        val signers = Roles.signerIds(acc.participants, acc.participantRoles, store.localShareIds())
        if (signers.size < acc.threshold) return null
        return "This device holds ${signers.size} of ${acc.participants.size} signing shares " +
            "(threshold ${acc.threshold}) and can sign alone. That is a demo setup, not a distributed vault."
    }

    private fun roleFor(id: String): String {
        val acc = store.account
        val role = Roles.roleOf(
            acc?.participants ?: emptyList(),
            acc?.participantRoles ?: emptyMap(),
            id,
        )
        return roleLabel(role)
    }

    private fun roleLabel(role: ParticipantRole): String {
        val key = "role_${role.id}"
        val localized = L.t(key)
        return if (localized == key) role.defaultLabel else localized
    }

    private fun fiatText(zat: Long): String? {
        if (fiatCurrency != "kzt" && fiatCurrency != "usd") return null
        val demo = prefs().getBoolean("rate_demo", false)
        val suffix = if (demo) " · demo" else ""
        return if (fiatCurrency == "kzt") {
            val rate = if (rateKzt > 0.0) rateKzt else prefs().getFloat("rate_kzt", 0f).toDouble()
            if (rate <= 0.0) return null
            "\u2248 " + String.format(java.util.Locale.US, "%,.0f", zat / 1e8 * rate)
                .replace(',', ' ') + " \u20B8" + suffix
        } else {
            val rate = if (rateUsd > 0.0) rateUsd else prefs().getFloat("rate_usd", 0f).toDouble()
            if (rate <= 0.0) return null
            "\u2248 $" + String.format(java.util.Locale.US, "%.2f", zat / 1e8 * rate) + suffix
        }
    }

    private fun refreshRate() {
        if (fiatCurrency != "kzt" && fiatCurrency != "usd") return
        val cachedK = prefs().getFloat("rate_kzt", 0f).toDouble()
        val cachedU = prefs().getFloat("rate_usd", 0f).toDouble()
        val age = System.currentTimeMillis() - prefs().getLong("rate_time", 0)
        if (cachedK > 0.0 && cachedU > 0.0 && age < 10 * 60_000) {
            rateKzt = cachedK
            rateUsd = cachedU
            return
        }
        io.execute {
            try {
                val url = java.net.URL(
                    "https://api.coingecko.com/api/v3/simple/price?ids=zcash&vs_currencies=kzt,usd",
                )
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val zec = org.json.JSONObject(body).getJSONObject("zcash")
                val kzt = zec.getDouble("kzt")
                val usd = zec.getDouble("usd")
                prefs().edit()
                    .putFloat("rate_kzt", kzt.toFloat())
                    .putFloat("rate_usd", usd.toFloat())
                    .putLong("rate_time", System.currentTimeMillis())
                    .putBoolean("rate_demo", false)
                    .apply()
                rateKzt = kzt
                rateUsd = usd
                main.post { if (currentScreen == "wallet") showDashboard(autoSync = false) }
            } catch (_: Throwable) {
                val fallbackK = cachedK.takeIf { it > 0.0 } ?: 309_500.0
                val fallbackU = cachedU.takeIf { it > 0.0 } ?: 570.0
                rateKzt = fallbackK
                rateUsd = fallbackU
                prefs().edit()
                    .putFloat("rate_kzt", fallbackK.toFloat())
                    .putFloat("rate_usd", fallbackU.toFloat())
                    .putLong("rate_time", System.currentTimeMillis())
                    .putBoolean("rate_demo", true)
                    .apply()
                main.post { if (currentScreen == "wallet") showDashboard(autoSync = false) }
            }
        }
    }

    data class Zip321(val address: String, val amount: String?, val memo: String?)

    private fun parseZecInput(text: String): ULong =
        parseZec(text.trim().replace(',', '.'))

    private fun parseZip321(raw: String): Zip321? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("zcash:", ignoreCase = true)) return null
        val rest = trimmed.substring(6)
        val q = rest.indexOf('?')
        val address = (if (q >= 0) rest.substring(0, q) else rest).trim()
        if (address.isEmpty()) return null
        var amount: String? = null
        var memo: String? = null
        if (q >= 0) {
            rest.substring(q + 1).split('&').forEach { pair ->
                val kv = pair.split('=', limit = 2)
                if (kv.size == 2) {
                    when (kv[0]) {
                        "amount" -> amount = kv[1]
                        "memo" -> memo = try {
                            val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                            String(Base64.decode(kv[1], flags), Charsets.UTF_8)
                        } catch (_: Throwable) {
                            try {
                                String(Base64.decode(kv[1], Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                            } catch (_: Throwable) { null }
                        }
                    }
                }
            }
        }
        return Zip321(address, amount, memo)
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, L.t("share")))
    }

    private fun invoiceList(): MutableList<org.json.JSONObject> = try {
        val arr = org.json.JSONArray(prefs().getString("invoices", "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it) }.toMutableList()
    } catch (_: Throwable) {
        mutableListOf()
    }

    private fun saveInvoices(list: List<org.json.JSONObject>) {
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it) }
        prefs().edit().putString("invoices", arr.toString()).apply()
    }

    private fun saveInvoice(amountZat: Long, memo: String, uri: String, tip: Long) {
        val list = invoiceList()
        list.add(0, org.json.JSONObject().apply {
            put("id", System.currentTimeMillis())
            put("amount", amountZat)
            put("memo", memo)
            put("uri", uri)
            put("tip", tip)
            put("paid", "")
            put("created", System.currentTimeMillis())
        })
        saveInvoices(list.take(20))
    }

    private fun showInvoiceQr(uri: String, amountZat: Long, memo: String, paid: Boolean) {
        renderInvoice(uri, amountZat, memo, paid, back = { showHistory() })
    }

    /** One invoice: amount, state, QR and the ZIP-321 link. [back] also serves system Back. */
    private fun renderInvoice(uri: String, amountZat: Long, memo: String, paid: Boolean, back: () -> Unit) {
        currentScreen = "invoice_result"
        invoiceBack = back
        render(page(title = L.t("invoice"), backTo = back) {
            addView(FrostUi.amount(this@MainActivity, amountZat, sizeSp = 40f).apply { setTextColor(TEXT) })
            fiatText(amountZat)?.let { addView(text(it, 13f, MUTED, mono = true)) }
            addView(spacer(10))
            addView(TextView(this@MainActivity).apply {
                text = if (paid) "Paid" else "Open \u00b7 waiting for payment"
                textSize = 12f
                typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_medium)
                setTextColor(if (paid) GREEN else WARN)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setBackgroundResource(R.drawable.fw_chip)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            })
            if (memo.isNotEmpty()) {
                addView(spacer(12))
                addView(text(memo, 15f, TEXT))
            }
            addView(spacer(20))
            val tile = qrTile(uri, "Invoice QR code")
            if (tile != null) {
                addView(tile)
            } else {
                addView(text("This link is too long for a QR code. Share it instead.", 13f, WARN))
            }
            addView(spacer(20))
            addView(rowBetween(
                sectionLabel("Payment link \u00b7 ZIP-321"),
                inlineAction(L.t("copy"), "Copy payment link") { copy(uri) },
            ))
            addView(spacer(6))
            addView(text(FrostFormat.breakable(uri, 8), 12f, MUTED, mono = true))
            addView(spacer(20))
            addView(primary(L.t("share")) { shareText(uri) })
            addView(spacer(12))
            addView(text(
                "Saved under Invoices in History. It is marked paid when an incoming payment of at " +
                    "least this amount arrives after the invoice was made.",
                12f, MUTED,
            ))
        })
    }

    private fun showInvoice() {
        currentScreen = "invoice"
        val acc = store.account ?: return
        if (acc.unifiedAddress.isEmpty()) {
            render(page(title = L.t("invoice"), backTo = { showDashboard() }) { addView(addressPending()) })
            return
        }
        val (amount, amountBox) = amountField()
        val memo = input("Order number or note (optional)").apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(INVOICE_MEMO_MAX_CHARS))
        }
        val fiatLine = text("", 13f, MUTED, mono = true)
        val memoCount = text("0 / $INVOICE_MEMO_MAX_CHARS", 12f, MUTED, mono = true)
        val reasonLine = text("", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var create: View? = null
        fun parsedZat(): Long? = try { parseZecInput(amount.text.toString()).toLong() } catch (_: Throwable) { null }
        fun blockedReason(): String? {
            val zat = parsedZat()
            return when {
                amount.text.isNullOrBlank() || zat == null -> "Enter the amount to request"
                zat <= 0 -> "The amount must be more than zero"
                else -> null
            }
        }
        val update: () -> Unit = {
            val zat = parsedZat()
            fiatLine.text = (if (zat != null && zat > 0) fiatText(zat) else null) ?: ""
            fiatLine.visibility = if (fiatLine.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            memoCount.text = "${memo.text.length} / $INVOICE_MEMO_MAX_CHARS"
            val reason = blockedReason()
            reasonLine.text = reason ?: ""
            reasonLine.visibility = if (reason == null) View.GONE else View.VISIBLE
            create?.isEnabled = reason == null
        }
        onEdit(amount, memo, onChange = update)
        render(page(title = L.t("invoice"), backTo = { showDashboard() }) {
            addView(text(
                "A ZIP-321 payment request. The payer scans the QR and pays the shared vault; " +
                    "the note travels in the encrypted memo.",
                14f, MUTED,
            ))
            addView(spacer(20))
            addView(sectionLabel("Amount"))
            addView(spacer(8))
            addView(amountBox)
            addView(spacer(6))
            addView(fiatLine)
            addView(spacer(18))
            addView(rowBetween(sectionLabel("Note"), memoCount))
            addView(spacer(8))
            addView(memo)
            addView(spacer(22))
            addView(reasonLine)
            addView(spacer(8))
            create = primary(L.t("create_invoice")) {
                if (blockedReason() != null) { update(); return@primary }
                buildInvoice(acc, amount.text.toString(), memo.text.toString())
            }
            addView(create)
        })
        update()
    }

    private fun buildInvoice(acc: VaultAccount, amountText: String, memoText: String) {
        val zat = try { parseZecInput(amountText) } catch (t: Throwable) {
            toast("Enter a valid amount"); return
        }
        if (zat == 0uL) { toast("Amount must be greater than zero"); return }
        val params = mutableListOf("amount=${zecInput(zat.toLong())}")
        val memo = memoText.trim().take(INVOICE_MEMO_MAX_CHARS)
        if (memo.isNotEmpty()) {
            val b64 = Base64.encodeToString(
                memo.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            params.add("memo=$b64")
        }
        val uri = "zcash:${acc.unifiedAddress}?" + params.joinToString("&")
        saveInvoice(zat.toLong(), memo, uri, status?.chainTip?.toLong() ?: 0L)
        renderInvoice(uri, zat.toLong(), memo, paid = false, back = { showInvoice() })
    }

    /** Small text action on the right of a section label ("Paste", "Max"). */
    private fun inlineAction(label: String, description: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            typeface = sans(true)
            setTextColor(TEXT)
            setPadding(dp(12), dp(10), 0, dp(10))
            contentDescription = description
            setOnClickListener { onClick() }
        }

    /** [restore]: refill the form with the last payment, when coming back from its review. */
    private fun showSend(restore: Boolean = false) {
        val acc = store.account
        val addr = input("Recipient testnet address", mono = true)
        val (amount, amountBox) = amountField()
        val memo = input(L.t("memo") + " (optional)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        val valid = text("", 13f, MUTED).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val fiatLine = text("", 13f, MUTED, mono = true)
        val memoCount = text("0 / $MEMO_MAX_BYTES bytes", 12f, MUTED, mono = true)
        val reasonLine = text("", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var reviewButton: View? = null

        // Address check; a missing or failing native call counts as invalid (fail closed).
        fun addressKindOrNull(a: String): String? = try {
            if (validateAddress(a)) (try { addressKind(a) } catch (_: Throwable) { "unified" }) else null
        } catch (_: Throwable) {
            null
        }

        fun parsedZat(): Long? = try {
            parseZecInput(amount.text.toString()).toLong()
        } catch (_: Throwable) {
            null
        }

        // Why Review is not available yet, or null when it is.
        fun blockedReason(): String? {
            val a = addr.text.toString().trim()
            val zat = parsedZat()
            val st = status
            val memoBytes = memo.text.toString().trim().toByteArray(Charsets.UTF_8).size
            return when {
                a.isEmpty() -> "Enter the recipient's address"
                addressKindOrNull(a) == null -> "That is not a valid testnet address"
                amount.text.isNullOrBlank() || zat == null -> "Enter an amount"
                zat <= 0 -> "The amount must be more than zero"
                memoBytes > MEMO_MAX_BYTES -> "The memo is longer than $MEMO_MAX_BYTES bytes"
                st != null && zat + SEND_FEE_ESTIMATE_ZAT > st.spendableZat.toLong() ->
                    if (st.balanceZat.toLong() > st.spendableZat.toLong()) {
                        "Only ${zec(st.spendableZat.toLong())} is spendable now. Received notes need 10 confirmations."
                    } else {
                        "More than the vault can spend: ${zec(st.spendableZat.toLong())} available"
                    }
                else -> null
            }
        }

        val update: () -> Unit = {
            val a = addr.text.toString().trim()
            when {
                a.isEmpty() -> { valid.text = ""; valid.setTextColor(MUTED) }
                else -> when (addressKindOrNull(a)) {
                    null -> { valid.text = "\u2717 Not a testnet address"; valid.setTextColor(DANGER) }
                    "unified" -> { valid.text = "\u2713 Unified address \u00b7 shielded"; valid.setTextColor(GREEN) }
                    "sapling" -> { valid.text = "\u26a0 Sapling \u00b7 legacy shielded"; valid.setTextColor(WARN) }
                    else -> { valid.text = "\u26a0 Transparent \u00b7 the payment will be public"; valid.setTextColor(WARN) }
                }
            }
            val zat = parsedZat()
            fiatLine.text = (if (zat != null && zat > 0) fiatText(zat) else null) ?: ""
            fiatLine.visibility = if (fiatLine.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            val bytes = memo.text.toString().trim().toByteArray(Charsets.UTF_8).size
            memoCount.text = "$bytes / $MEMO_MAX_BYTES bytes"
            memoCount.setTextColor(if (bytes > MEMO_MAX_BYTES) DANGER else MUTED)
            val reason = blockedReason()
            reasonLine.text = reason ?: ""
            reasonLine.visibility = if (reason == null) View.GONE else View.VISIBLE
            reviewButton?.isEnabled = reason == null
        }
        onEdit(addr, amount, memo, onChange = update)
        if (restore && lastSendTo.isNotEmpty()) {
            addr.setText(lastSendTo)
            if (lastSendAmount > 0) amount.setText(zecInput(lastSendAmount))
            memo.setText(lastSendMemo)
        }

        render(navPage("send", L.t("send")) {
            addView(rowBetween(
                sectionLabel("To"),
                inlineAction(L.t("paste"), "Paste address or payment link") {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                    if (clip.isNotEmpty()) {
                        val invoice = parseZip321(clip)
                        if (invoice != null) {
                            addr.setText(invoice.address)
                            invoice.amount?.let { amount.setText(it) }
                            invoice.memo?.let { memo.setText(it) }
                            toast("Payment link loaded")
                        } else {
                            addr.setText(clip.trim())
                        }
                    }
                },
            ))
            addView(addr)
            addView(spacer(6))
            addView(valid)
            addView(spacer(18))
            addView(rowBetween(
                sectionLabel("Amount"),
                inlineAction("Max", "Use the maximum spendable amount") {
                    val st = status
                    if (st == null) { toast("Sync first to know the spendable balance"); return@inlineAction }
                    val max = st.spendableZat.toLong() - SEND_FEE_ESTIMATE_ZAT
                    if (max <= 0) { toast("Nothing spendable yet"); return@inlineAction }
                    amount.setText(zecInput(max))
                },
            ))
            addView(amountBox)
            addView(spacer(6))
            val st = status
            addView(text(
                if (st != null) {
                    "Available ${zec(st.spendableZat.toLong())} \u00b7 fee \u2248 ${zec(SEND_FEE_ESTIMATE_ZAT)}"
                } else {
                    "Not synced yet \u00b7 fee \u2248 ${zec(SEND_FEE_ESTIMATE_ZAT)}"
                },
                12f, MUTED, mono = true,
            ))
            addView(fiatLine)
            addView(spacer(18))
            addView(rowBetween(sectionLabel(L.t("memo")), memoCount))
            addView(spacer(6))
            addView(memo)
            addView(spacer(6))
            addView(text("Encrypted to the recipient. Signers see it when they review.", 12f, MUTED))
            if (acc != null) {
                val local = Roles.signerIds(acc.participants, acc.participantRoles, store.localShareIds()).size
                addView(spacer(18))
                addView(noticeCard(R.drawable.fw_card_muted) {
                    addView(text(
                        "Needs ${acc.threshold} of ${acc.participants.size} signatures. " +
                            when {
                                local >= acc.threshold -> "This phone holds $local, so it signs alone."
                                local > 0 -> "This phone signs once; the others approve on their phones."
                                else -> "This phone holds no signing share."
                            },
                        13f, TEXT,
                    ))
                })
            }
            addView(spacer(18))
            addView(reasonLine)
            addView(spacer(8))
            reviewButton = primary(L.t("review")) {
                if (blockedReason() != null) { update(); return@primary }
                val a = addr.text.toString().trim()
                if (!validateAddress(a)) { toast("Enter a valid testnet address"); return@primary }
                val zat = try { parseZecInput(amount.text.toString()) } catch (t: Throwable) {
                    toast("Enter a valid amount"); return@primary
                }
                if (zat == 0uL) { toast("Amount must be greater than zero"); return@primary }
                lastSendTo = a
                lastSendAmount = zat.toLong()
                lastSendMemo = memo.text.toString().trim()
                busy("Selecting notes and building the transaction…") {
                    try {
                        val prop = walletProposePczt(
                            store.dbPath,
                            a,
                            zat,
                            lastSendMemo.ifEmpty { null },
                        )
                        pendingProposal = prop
                        main.post { hideBusy(); showReview(prop) }
                    } catch (t: Throwable) {
                        main.post { hideBusy(); showError("Cannot build transaction", t) { showSend(restore = true) } }
                    }
                }
            }
            addView(reviewButton)
        })
        update()
    }

    /**
     * The sender's review of a payment built on this phone. The screen shows
     * the PCZT as decoded here, not the form that was typed; signing still
     * passes [inspectedProposalOrRefuse] again before any share is used.
     */
    private fun showReview(prop: PcztProposal) {
        currentScreen = "review"
        val acc = store.account
        val akHex = acc?.fvkHex?.take(64) ?: ""
        if (akHex.isEmpty()) {
            renderOwnReviewUnavailable("This phone has no vault key to inspect the payment with.")
            return
        }
        render(page(title = "Review payment", backTo = { showSend(restore = true) }) {
            addView(text("Reading the transaction on this phone\u2026", 15f, MUTED))
        })
        val address = vaultAddressForInspection(acc)
        io.execute {
            var error: String? = null
            val inspected = try {
                SecurityBridge.inspect(prop.pczt, inspectionKey(acc), address)
            } catch (t: Throwable) {
                error = errText(t)
                null
            }
            main.post {
                if (currentScreen != "review" || pendingProposal !== prop) return@post
                if (inspected == null) {
                    renderOwnReviewUnavailable(error ?: "The inspector returned nothing.")
                } else {
                    renderOwnReview(prop, inspected)
                }
            }
        }
    }

    private fun renderOwnReview(prop: PcztProposal, view: SignerTxViewData) {
        val acc = store.account ?: return showWelcome()
        val participants = acc.participants
        val roles = acc.participantRoles
        val localIds = store.localShareIds()
        val localSigners = Roles.signerIds(participants, roles, localIds)
        val localAuditors = Roles.auditorIds(participants, roles, localIds)
        val threshold = acc.threshold
        val ak = acc.fvkHex.take(64)
        val address = vaultAddressForInspection(acc)
        val decision = ReviewPolicy.evaluate(view, ak, address)
        val extra = mutableListOf<String>()
        if (view.amountZat != lastSendAmount) {
            extra += "The transaction pays ${zec(view.amountZat)}, not the ${zec(lastSendAmount)} you entered."
        }
        val model = SignerReviewMapping.model(
            view = view,
            request = null,
            decision = decision,
            extraRefusals = extra,
            expectedAkHex = ak,
            vaultAddress = address,
            threshold = threshold,
            participants = participants.size,
            requesterRole = null,
            deviceFingerprint = DeviceIdentity.current()?.let { IdentityDisplay.short(it.fingerprint) },
            proposalSighashHex = prop.sighashHex,
        )
        val canApprove = decision.canApprove && extra.isEmpty() && model.canApprove

        var approveLabel: String? = null
        var onApprove: () -> Unit = {}
        val notice: String?
        when {
            localSigners.size >= threshold -> {
                approveLabel = "Sign \u00b7 $threshold of ${participants.size}"
                onApprove = { signProposal(prop, localSigners.take(threshold)) }
                notice = deviceShareWarning()
            }
            localSigners.isEmpty() && localAuditors.isNotEmpty() -> notice =
                "This phone holds only auditor share(s) ${localAuditors.joinToString(", ")}. " +
                    "Auditor shares are view-only in this app and cannot sign."
            acc.distributed && localSigners.isNotEmpty() -> {
                approveLabel = "Ask co-signers"
                onApprove = { askDistributedPass(prop) }
                notice = "The other signers are on their own phones. Open Signing there first: " +
                    "each phone decodes this payment and approves or rejects it."
            }
            else -> notice = "A signing share from another participant is needed to reach $threshold signers."
        }

        render(ReviewScreen.build(
            this,
            if (canApprove) model else model.copy(refusals = model.refusals.ifEmpty { listOf("The payment is incomplete.") }),
            onBack = { showSend(restore = true) },
            onReject = { showSend(restore = true) },
            onApprove = { if (canApprove) onApprove() },
            footnote = ReviewPolicy.IRREVERSIBLE_WARNING + "\n\nRoles are application policy. " + Roles.DISCLAIMER,
            approveLabel = approveLabel,
            rejectLabel = "Edit",
            refusedLabel = "Back to edit",
            notice = notice,
        ))
    }

    private fun renderOwnReviewUnavailable(reason: String) {
        render(page(title = "Review payment", backTo = { showSend(restore = true) }) {
            addView(noticeCard(R.drawable.fw_card_danger) {
                addView(text("This phone will not sign", 15f, DANGER, bold = true))
                addView(spacer(6))
                addView(text(
                    "The payment could not be decoded here, so this phone cannot show what it " +
                        "would sign. Signing is disabled.",
                    13f, TEXT,
                ))
                addView(spacer(6))
                addView(text(reason, 12f, DANGER, mono = true))
            })
            addView(spacer(14))
            addView(primary("Back to edit") { showSend(restore = true) })
        })
    }

    private fun showError(title: String, t: Throwable, retry: (() -> Unit)? = null) {
        val builder = FrostSheet(this)
            .setTitle(title)
            .setMessage(humanError(t))
        if (retry != null) {
            builder.setPositiveButton("Retry") { _, _ -> retry() }
            builder.setNegativeButton("Close", null)
        } else {
            builder.setPositiveButton("Close", null)
        }
        builder.show()
    }

    /**
     * Hard review-first gate for **any** path that consumes a proposal.
     *
     * Returns null (and shows the reason) when the PCZT cannot be inspected,
     * when the signer-inspection binding is missing, or when the parsed
     * transaction disagrees with the reviewed intent. There is deliberately no
     * fallback: if this device cannot show what it signs, it does not sign.
     */
    private fun inspectedProposalOrRefuse(prop: PcztProposal): SignerTxViewData? {
        val acc = store.account ?: run {
            toast("No vault")
            return null
        }
        val ak = acc.fvkHex.take(64)
        val address = vaultAddressForInspection(acc)
        val view = try {
            SecurityBridge.inspect(prop.pczt, inspectionKey(acc), address)
        } catch (t: Throwable) {
            showRefusalDialog("Signer inspection failed", errText(t))
            return null
        }
        val decision = ReviewPolicy.evaluate(view, ak, address)
        val sighashOk = view.sighashHex.isNotBlank() &&
            view.sighashHex.equals(prop.sighashHex, ignoreCase = true)
        val reasons = mutableListOf<String>()
        reasons.addAll(decision.reasons)
        if (!sighashOk) reasons.add("The inspected sighash does not match the proposal.")
        if (reasons.isNotEmpty()) {
            showRefusalDialog("Refusing to sign", reasons.joinToString("\n\n") { "• $it" })
            return null
        }
        return view
    }

    private fun showRefusalDialog(title: String, reason: String) {
        FrostSheet(this)
            .setTitle(title)
            .setMessage("$reason\n\nNothing was signed.")
            .setPositiveButton("OK", null)
            .show()
    }

    /**
     * Local multi-share signing. Gated by the device authentication bound to
     * the wrap secret; the PCZT must pass signer inspection first.
     */
    private fun signProposal(prop: PcztProposal, signerIds: List<String>) {
        val acc = store.account ?: return toast("No vault")
        val threshold = acc.threshold
        val ids = signerIds.filter { Roles.canSign(acc.participants, acc.participantRoles, it) }
        if (ids.size < threshold) {
            toast("Not enough signing shares on this device (auditor shares cannot sign)")
            return
        }
        if (inspectedProposalOrRefuse(prop) == null) return

        authorizeSecrets("Sign transaction") {
            showProgress(SigningStage.SIGNING, approvals = threshold)
            busy("Combining the FROST signature…", quiet = true) {
                try {
                    val useIds = ids.take(threshold)
                    val entryIds = useIds.map { it.toInt().toUShort() }
                    val shares = useIds.map { store.shareFor(it) }
                    var pczt = prop.pczt
                    for (spend in prop.spends) {
                        val signers = shares.map { Signer(it) }
                        val commitments = signers.map { it.commit() }
                        val session = Session(prop.sighashHex, spend.alphaHex, shares[0])
                        val pkg = session.buildPackageWithIds(entryIds, commitments)
                        val sigShares = signers.mapIndexed { i, signer ->
                            // Prefer the checked round-2 call (Rust cross-checks
                            // the expected sighash); fall back only if absent.
                            SecurityBridge.signShareChecked(
                                signer, pkg, spend.alphaHex, prop.sighashHex,
                            ) ?: signer.signWithAlpha(pkg, spend.alphaHex)
                        }
                        for (i in signers.indices) {
                            val ok = signers[i].verifyShare(
                                pkg, sigShares[i], shares[i].verifyingShareHex(), spend.alphaHex,
                            )
                            if (!ok) error("signature share $i failed verification")
                        }
                        val sig = session.aggregateWithIds(entryIds, pkg, sigShares)
                        val rk = session.randomizedGroupKeyHex()
                        if (!session.verifyFinal(sig, rk)) error("aggregated signature does not verify")
                        if (sig.size != 64) error("unexpected signature length")
                        pczt = applySpendSignature(pczt, prop.sighashHex, spend.actionIndex, sig.toHex(), spend.pool)
                    }
                    main.post {
                        hideBusy()
                        showProgress(SigningStage.PROVING, approvals = threshold)
                        busy("Creating the Halo 2 proof…", quiet = true) {
                            try {
                                val tx = proveAndExtract(pczt)
                                lastTx = tx.txBytes
                                lastTxid = tx.txidHex
                                logSigning(prop.sighashHex, tx.txidHex, "proved")
                                store.lockSecrets()
                                main.post { hideBusy(); showProgress(SigningStage.READY, approvals = threshold) }
                            } catch (t: Throwable) {
                                store.lockSecrets()
                                main.post {
                                    hideBusy()
                                    showProgress(SigningStage.PROVING, approvals = threshold, failed = humanError(t))
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    store.lockSecrets()
                    main.post {
                        hideBusy()
                        showProgress(SigningStage.SIGNING, approvals = threshold, failed = humanError(t) + " \u00b7 nothing was sent")
                    }
                }
            }
        }
    }

    // Progress of the payment being sent from this phone (canvas artboard "Signing progress").
    private var progressStage = SigningStage.SIGNING
    private var progressApprovals = 0
    private var progressFailed: String? = null
    private var progressNote: String? = null

    private fun showProgress(stage: SigningStage, approvals: Int, failed: String? = null, note: String? = null) {
        currentScreen = "progress"
        progressStage = stage
        progressApprovals = approvals
        progressFailed = failed
        progressNote = note
        val acc = store.account
        val threshold = acc?.threshold ?: 2
        val fee = pendingProposal?.feeZat?.toLong() ?: 0
        val running = failed == null && stage in setOf(
            SigningStage.WAITING_FOR_SIGNERS, SigningStage.SIGNING, SigningStage.PROVING, SigningStage.BROADCASTING,
        )
        val toWallet = ProgressScreen.Action("Back to wallet") { showDashboard() }
        val (primary, secondary, hint) = when {
            running -> Triple(null, null, when (stage) {
                SigningStage.WAITING_FOR_SIGNERS ->
                    "The other signers review this payment on their phones. Keep this screen open."
                SigningStage.PROVING -> "Creating the proof takes up to a minute. Nothing is sent yet."
                SigningStage.BROADCASTING -> "Sending to lightwalletd\u2026"
                else -> "Nothing is sent until you confirm."
            })
            stage == SigningStage.READY ->
                Triple(ProgressScreen.Action("Broadcast now") { confirmBroadcast() },
                    ProgressScreen.Action("Not now") { showDashboard() },
                    "Broadcasting is irreversible. The transaction goes to lightwalletd as it is.")
            stage == SigningStage.BROADCASTING ->
                Triple(ProgressScreen.Action("Try again") { doBroadcast() }, toWallet, null)
            stage == SigningStage.SENT ->
                Triple(ProgressScreen.Action("View history") { showHistory() }, toWallet, note)
            else -> Triple(
                pendingProposal?.let { prop -> ProgressScreen.Action("Back to review") { showReview(prop) } }
                    ?: toWallet,
                if (pendingProposal != null) toWallet else null,
                null,
            )
        }
        // The txid exists once the proof is done; earlier stages may still hold the previous payment's.
        val txid = if (stage >= SigningStage.READY) lastTxid else null
        render(ProgressScreen.build(
            this,
            amountZat = lastSendAmount,
            recipient = lastSendTo,
            feeZat = fee,
            steps = SigningSteps.of(stage, approvals, threshold, builtBy = "this phone", failedReason = failed),
            txidHex = txid,
            primary = primary,
            secondary = secondary,
            onCopyTxid = { copy(it) },
            note = hint,
            memo = lastSendMemo.ifEmpty { null },
        ))
    }

    private fun confirmBroadcast() {
        val fee = pendingProposal?.feeZat?.toLong() ?: 0
        FrostSheet(this)
            .setTitle("Broadcast transaction?")
            .setMessage("Send ${zec(lastSendAmount)} to ${shortTxid(lastSendTo)}\nFee ${zec(fee)}\n\nThis cannot be undone.")
            .setPositiveButton("Broadcast") { _, _ -> doBroadcast() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun doBroadcast() {
        val tx = lastTx ?: return
        val txid = lastTxid ?: ""
        val approvals = progressApprovals
        showProgress(SigningStage.BROADCASTING, approvals)
        busy("Broadcasting to testnet\u2026", quiet = true) {
            try {
                val res = walletBroadcast(tx, store.account?.server ?: DEFAULT_SERVER)
                addPendingTx(txid, lastSendAmount, lastSendTo, lastSendMemo)
                main.post {
                    hideBusy()
                    lastTx = null
                    showProgress(
                        SigningStage.SENT, approvals,
                        note = if (res == "accepted") "Accepted by lightwalletd. History shows it as pending until it is mined." else res,
                    )
                    pendingProposal = null
                }
            } catch (t: Throwable) {
                main.post { hideBusy(); showProgress(SigningStage.BROADCASTING, approvals, failed = humanError(t)) }
            }
        }
    }

    data class HistItem(
        val txid: String,
        val amount: Long,
        val height: Long,
        val fee: Long?,
        val pending: Boolean,
        val to: String?,
        val memo: String? = null,
    )

    private fun showHistory() {
        currentScreen = "history"
        val rows = try {
            walletHistory(store.dbPath)
        } catch (t: Throwable) {
            render(navPage("history", L.t("history"), onRefresh = { syncQuiet(force = true) }) {
                addView(noticeCard(R.drawable.fw_card_danger) {
                    addView(text("Could not read history", 15f, DANGER, bold = true))
                    addView(spacer(6))
                    addView(text(humanError(t), 13f, TEXT))
                })
            })
            return
        }
        val ids = rows.map { it.txidHex }.toSet()
        pendingTxs().forEach { if (ids.contains(it.optString("txid"))) clearPending(it.optString("txid")) }
        val pending = pendingTxs().filter { !ids.contains(it.optString("txid")) }
        val invoices = invoiceList()
        val memoByTx = mutableMapOf<String, String>()
        var invoicesChanged = false
        invoices.forEach { inv ->
            val paidTx = inv.optString("paid")
            if (paidTx.isNotEmpty()) {
                memoByTx[paidTx] = inv.optString("memo")
                return@forEach
            }
            val amount = inv.optLong("amount", 0)
            if (amount <= 0) return@forEach
            val tip = inv.optLong("tip", 0)
            val match = rows.firstOrNull { r ->
                r.deltaZat > 0 && r.deltaZat >= amount && r.height > tip &&
                    !memoByTx.containsKey(r.txidHex)
            }
            if (match != null) {
                inv.put("paid", match.txidHex)
                memoByTx[match.txidHex] = inv.optString("memo")
                invoicesChanged = true
            }
        }
        if (invoicesChanged) saveInvoices(invoices)
        render(navPage("history", L.t("history"), onRefresh = { syncQuiet(force = true) }) {
            if (rows.isEmpty() && pending.isEmpty() && invoices.isEmpty()) {
                addView(spacer(40))
                addView(iconCircle(R.drawable.transaction_filled_24, MUTED, 56).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { gravity = Gravity.CENTER_HORIZONTAL }
                })
                addView(spacer(16))
                addView(text("No transactions yet", 18f, TEXT, bold = true).apply { gravity = Gravity.CENTER })
                addView(spacer(6))
                addView(text(
                    "Payments to and from the vault appear here after they are mined.",
                    14f, MUTED,
                ).apply { gravity = Gravity.CENTER })
                addView(spacer(24))
                addView(primary(L.t("receive")) { showReceive() })
                return@navPage
            }
            if (pending.isNotEmpty()) {
                addView(sectionLabel(L.t("pending")))
                addView(spacer(8))
                addView(listGroup(pending.map { o ->
                    historyRow(HistItem(
                        txid = o.optString("txid"),
                        amount = -o.optLong("amount", 0),
                        height = -1,
                        fee = null,
                        pending = true,
                        to = o.optString("to").ifEmpty { null },
                        memo = o.optString("memo").ifEmpty { null },
                    ))
                }))
                addView(spacer(22))
            }
            if (rows.isNotEmpty()) {
                addView(sectionLabel("Transactions"))
                addView(spacer(8))
                addView(listGroup(rows.map { r ->
                    historyRow(HistItem(
                        txid = r.txidHex,
                        amount = r.deltaZat,
                        height = r.height,
                        fee = r.feeZat?.toLong(),
                        pending = false,
                        to = null,
                        memo = memoByTx[r.txidHex],
                    ))
                }))
                addView(spacer(22))
            }
            if (invoices.isNotEmpty()) {
                addView(sectionLabel(L.t("invoices")))
                addView(spacer(8))
                addView(listGroup(invoices.take(5).map { inv ->
                    val paid = inv.optString("paid").isNotEmpty()
                    val amount = inv.optLong("amount", 0)
                    val memo = inv.optString("memo")
                    val uri = inv.optString("uri")
                    listRow(
                        title = memo.ifEmpty { L.t("invoice") },
                        subtitle = if (paid) "Paid" else "Open \u00b7 waiting for payment",
                        subtitleColor = if (paid) GREEN else WARN,
                        value = FrostFormat.zec(amount),
                        icon = R.drawable.qr_code_24,
                        onClick = { showInvoiceQr(uri, amount, memo, paid) },
                    )
                }))
                addView(spacer(22))
            }
            addView(text(
                "Pull down to refresh \u00b7 ${rows.size} confirmed, ${pending.size} pending",
                12f, MUTED,
            ))
        })
    }

    private fun historyRow(item: HistItem): View {
        val incoming = item.amount >= 0
        val title = when {
            item.pending -> L.t("sending")
            incoming -> L.t("received")
            else -> L.t("sent")
        }
        val subtitle = item.memo?.takeIf { it.isNotEmpty() }
            ?: if (item.pending) "Waiting for a block" else "Block ${item.height}"
        return listRow(
            title = title,
            subtitle = subtitle,
            value = FrostFormat.signedZec(item.amount),
            valueColor = if (incoming) GREEN else TEXT,
            valueSub = if (item.pending) L.t("pending") else shortTxid(item.txid),
            valueSubColor = if (item.pending) WARN else MUTED,
            icon = if (incoming) R.drawable.arrow_in_24 else R.drawable.arrow_out_24,
            iconTint = if (incoming) GREEN else TEXT,
            onClick = { showTxDetail(item) },
        )
    }

    /** An icon centred in a filled circle (S2), as in the list rows and empty states. */
    private fun iconCircle(icon: Int, tint: Int, sizeDp: Int = 40): View =
        FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(S2) }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(icon)
                imageTintList = android.content.res.ColorStateList.valueOf(tint)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(sizeDp / 2), dp(sizeDp / 2), Gravity.CENTER))
        }

    /**
     * One row of a grouped list: optional round icon, title and subtitle on the
     * left, a mono value (and a line under it) on the right, a chevron when it
     * opens something.
     */
    private fun listRow(
        title: String,
        subtitle: String? = null,
        subtitleColor: Int = MUTED,
        value: CharSequence? = null,
        valueColor: Int = TEXT,
        valueSub: String? = null,
        valueSubColor: Int = MUTED,
        icon: Int? = null,
        iconTint: Int = TEXT,
        badge: String? = null,
        badgeStrong: Boolean = false,
        titleColor: Int = TEXT,
        monoValue: Boolean = true,
        chevron: Boolean = false,
        onClick: (() -> Unit)? = null,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(16), dp(12), dp(14), dp(12))
        if (icon != null) {
            addView(iconCircle(icon, iconTint), LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
        } else if (badge != null) {
            // Participant number in a circle; filled (inverted) for this phone's shares.
            addView(TextView(this@MainActivity).apply {
                text = badge
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = FrostUi.mono(this@MainActivity)
                setTextColor(if (badgeStrong) INK else TEXT)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (badgeStrong) ACCENT else S2)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 15f, titleColor, bold = true))
            if (!subtitle.isNullOrEmpty()) {
                addView(spacer(2))
                addView(text(subtitle, 13f, subtitleColor).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value != null) {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                // Explicit WRAP_CONTENT: match_parent children next to the 1 px spacer
                // would collapse this wrap_content column to 1 px.
                val wrap = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
                addView(text(value, 15f, valueColor, bold = !monoValue, mono = monoValue), wrap())
                if (!valueSub.isNullOrEmpty()) {
                    addView(text(valueSub, 12f, valueSubColor, mono = monoValue), wrap().apply { topMargin = dp(2) })
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
        }
        if (chevron || (onClick != null && value == null)) {
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.fw_back_24)
                rotation = 180f
                imageTintList = android.content.res.ColorStateList.valueOf(MUTED)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(8) })
        }
        contentDescription = listOfNotNull(title, subtitle, value?.toString(), valueSub).joinToString(", ")
        if (onClick != null) {
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            foreground = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, ripple.resourceId)
            setOnClickListener { onClick() }
        }
    }

    private fun listGroup(vararg rows: View): View = listGroup(rows.toList())

    /** Rows in one card, hairlines between them (inset past the icon). */
    private fun listGroup(rows: List<View>): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.fw_card)
        clipToOutline = true
        rows.forEachIndexed { i, row ->
            if (i > 0) {
                addView(View(this@MainActivity).apply { setBackgroundColor(HAIR) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { leftMargin = dp(16) })
            }
            addView(row)
        }
    }

    private fun showTxDetail(item: HistItem) {
        currentScreen = "tx_detail"
        val incoming = item.amount >= 0
        render(page(title = if (item.pending) "Pending payment" else if (incoming) "Received" else "Sent", backTo = { showHistory() }) {
            addView(text(FrostFormat.signedZec(item.amount) + " ZEC", 36f, if (incoming) GREEN else TEXT, mono = true).apply {
                letterSpacing = -0.03f
            })
            fiatText(kotlin.math.abs(item.amount))?.let { addView(text(it, 13f, MUTED, mono = true)) }
            addView(spacer(10))
            addView(TextView(this@MainActivity).apply {
                text = if (item.pending) "Waiting for a block" else "Confirmed \u00b7 block ${item.height}"
                textSize = 12f
                typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_medium)
                setTextColor(if (item.pending) WARN else GREEN)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setBackgroundResource(R.drawable.fw_chip)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            })
            item.memo?.takeIf { it.isNotEmpty() }?.let {
                addView(spacer(14))
                addView(text(it, 15f, TEXT))
            }
            addView(spacer(22))
            addView(noticeCard(R.drawable.fw_card) {
                addView(FrostUi.detailRow(this@MainActivity, "Direction", if (incoming) "received" else "sent"))
                addView(FrostUi.detailRow(this@MainActivity, "Status", if (item.pending) "pending" else "confirmed"))
                if (!item.pending) addView(FrostUi.detailRow(this@MainActivity, "Block", item.height.toString()))
                item.fee?.let { addView(FrostUi.detailRow(this@MainActivity, "Fee", FrostFormat.zec(it) + " ZEC")) }
            })
            item.to?.let { to ->
                addView(spacer(20))
                labelled("To", FrostUi.addressText(this@MainActivity, to),
                    action = inlineAction(L.t("copy"), "Copy recipient address") { copy(to) })
            }
            addView(spacer(20))
            labelled("Transaction ID", text(FrostFormat.breakable(item.txid, 8), 13f, MUTED, mono = true),
                action = inlineAction(L.t("copy"), "Copy transaction id") { copy(item.txid) })
            if (item.pending) {
                addView(spacer(18))
                addView(text(
                    "lightwalletd accepted the broadcast. It moves to confirmed once mined; pull to refresh History.",
                    12f, MUTED,
                ))
            }
        })
    }

    private fun showParticipants() {
        currentScreen = "participants"
        val acc = store.account ?: return
        val local = store.localShareIds()
        render(page(title = L.t("participants")) {
            deviceShareWarning()?.let { warning ->
                addView(noticeCard(R.drawable.fw_card_warning) { addView(text(warning, 13f, TEXT)) })
                addView(spacer(18))
            }
            addView(text("${acc.threshold} of ${acc.participants.size}", 36f, TEXT, mono = true).apply { letterSpacing = -0.03f })
            addView(text("signatures approve a payment", 14f, MUTED))
            addView(spacer(22))
            addView(sectionLabel("Participants"))
            addView(spacer(8))
            addView(listGroup(acc.participants.map { id ->
                val isLocal = local.contains(id)
                listRow(
                    title = roleFor(id),
                    subtitle = "Participant $id \u00b7 " + if (isLocal) "on this phone" else "another phone",
                    badge = id,
                    badgeStrong = isLocal,
                    chevron = true,
                    onClick = { showRoles() },
                )
            }))
            addView(spacer(22))
            addView(sectionLabel("Shares"))
            addView(spacer(8))
            addView(listGroup(
                listOf(
                    listRow(
                        title = "Device identities and roster",
                        subtitle = "Bind each share to a phone",
                        icon = R.drawable.shield_24,
                        onClick = { showRoster() },
                    ),
                    listRow(
                        title = "Import a participant share",
                        subtitle = "From a backup file and its passphrase",
                        icon = R.drawable.arrow_in_24,
                        onClick = { openBackup.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    ),
                ) + local.map { id ->
                    listRow(
                        title = "Export backup for participant $id",
                        subtitle = "Encrypted file; asks for the device lock",
                        icon = R.drawable.arrow_out_24,
                        onClick = { exportShare(id) },
                    )
                },
            ))
            addView(spacer(12))
            addView(text(
                "A backup's share field is encrypted with Argon2id and XChaCha20-Poly1305. Treat the " +
                    "file and its passphrase as cash.",
                12f, MUTED,
            ))
            addView(spacer(22))
            addView(sectionLabel("Keys"))
            addView(spacer(8))
            addView(noticeCard(R.drawable.fw_card) {
                addView(text("Group key", 12f, MUTED))
                addView(spacer(2))
                addView(text(FrostFormat.breakable(acc.fvkHex.take(64), 8), 13f, TEXT, mono = true))
                addView(spacer(12))
                addView(text("This phone", 12f, MUTED))
                addView(spacer(2))
                addView(text(
                    DeviceIdentity.labelOrUnavailable(store.stateDir).removePrefix("Device identity "),
                    13f, TEXT, mono = true,
                ))
            })
            addView(spacer(14))
            addView(text(Roles.DISCLAIMER, 12f, MUTED))
        })
    }

    // ---------- roles & local audit ----------

    private fun showRoles() {
        currentScreen = "roles"
        val acc = store.account ?: return showWelcome()
        val participants = acc.participants
        val stored = acc.participantRoles
        val local = store.localShareIds()
        val events = store.auditRecords()
        val valid = store.auditValid()

        render(page(title = "Roles and audit", backTo = { showParticipants() }) {
            addView(noticeCard(R.drawable.fw_card_warning) {
                addView(text("Application policy, not cryptography", 14f, TEXT, bold = true))
                addView(spacer(4))
                addView(text(Roles.DISCLAIMER, 13f, TEXT))
            })
            Roles.policyWarning(participants, stored, acc.threshold)?.let { warning ->
                addView(spacer(10))
                addView(noticeCard(R.drawable.fw_card_warning) { addView(text(warning, 13f, TEXT)) })
            }
            addView(spacer(22))
            addView(sectionLabel("Participants"))
            addView(spacer(8))
            addView(listGroup(participants.map { id ->
                val role = Roles.roleOf(participants, stored, id)
                listRow(
                    title = roleLabel(role),
                    titleColor = if (role.canSign) TEXT else WARN,
                    subtitle = "Participant $id \u00b7 " + when {
                        !role.canSign -> "view-only in this app, no signing path"
                        local.contains(id) -> "signing share on this phone"
                        else -> "another phone"
                    },
                    badge = id,
                    badgeStrong = local.contains(id),
                    chevron = true,
                    onClick = { pickRole(id) },
                )
            }))
            addView(spacer(8))
            addView(text("Tap a participant to change its role. Changes ask for the device lock.", 12f, MUTED))
            addView(spacer(22))
            addView(rowBetween(
                sectionLabel("Local audit log"),
                text(
                    if (valid) "\u2713 chain verified" else "\u2717 chain invalid",
                    12f, if (valid) GREEN else DANGER,
                ),
            ))
            addView(spacer(8))
            if (!valid) {
                addView(noticeCard(R.drawable.fw_card_danger) {
                    addView(text("The local log may have been altered: its hash chain does not verify.", 13f, TEXT))
                })
                addView(spacer(8))
            }
            if (events.isEmpty()) {
                addView(text("No role or composition changes recorded yet.", 14f, MUTED))
            } else {
                addView(listGroup(events.takeLast(8).reversed().map { event ->
                    listRow(
                        title = event.action.replace('_', ' '),
                        subtitle = "${event.before} \u2192 ${event.after}\n${fmt.format(Date(event.timestampMillis))} \u00b7 ${event.actor}",
                    )
                }))
            }
            addView(spacer(10))
            addView(text(
                "${events.size} event(s), stored only on this phone and chained with SHA-256. Not " +
                    "anchored on-chain; deleted with the vault.",
                12f, MUTED,
            ))
        })
    }

    private fun pickRole(participantId: String) {
        val acc = store.account ?: return
        val roles = ParticipantRole.values().toList()
        val current = Roles.roleOf(acc.participants, acc.participantRoles, participantId)
        FrostSheet(this)
            .setTitle("Role for participant $participantId")
            .setMessage("Current: ${roleLabel(current)}")
            .setItems(roles.map { roleLabel(it) }.toTypedArray()) { _, which ->
                applyRoleChange(participantId, roles[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyRoleChange(participantId: String, role: ParticipantRole) {
        val acc = store.account ?: return
        val participants = acc.participants
        val before = Roles.roleIdOf(participants, acc.participantRoles, participantId)
        if (before == role.id) return
        requireUserAuth("Change participant role") {
            val current = store.account ?: return@requireUserAuth
            if (!current.participants.contains(participantId)) return@requireUserAuth
            val updated = Roles.withChange(
                current.participants,
                current.participantRoles,
                participantId,
                role,
            )
            store.saveAccount(current.copy(participantRoles = updated))
            store.appendAudit(
                localActor(),
                "role_change",
                "$participantId:$before",
                "$participantId:${role.id}",
            )
            toast("Role updated: participant $participantId → ${roleLabel(role)}")
            showRoles()
        }
    }

    private fun localActor(): String =
        store.localShareIds().firstOrNull()?.let { "participant:$it" } ?: "device"

    // ---------- device identity & vault roster ----------

    private fun showRoster() {
        currentScreen = "roster"
        val acc = store.account ?: return showWelcome()
        val relay = input("host:port", mono = true).apply { setText(relayDefault()) }
        val pass = input("Same as on the other phones", password = true)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val status = text("Load the roster, or adopt this phone if the vault predates rosters.", 13f, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val check = CheckBox(this).apply {
            text = "I compared these fingerprints with the other participants out of band"
            setTextColor(TEXT)
            textSize = 14f
            typeface = sans(false)
            buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            visibility = View.GONE
        }
        var currentSummary: RosterSummary? = null
        var confirmButton: View? = null

        fun updateConfirmUi() {
            val button = confirmButton as? MaterialButton ?: return
            val confirmed = currentSummary?.let {
                RosterAdoptions.state.isConfirmed(it.rosterHashHex)
            } == true
            button.text = if (confirmed) "Roster confirmed on this device" else "Confirm roster fingerprints"
            button.isEnabled = !confirmed
        }

        val confirmView = secondary("Confirm roster fingerprints") {
            val summary = currentSummary
            if (summary == null) {
                toast("Load or adopt the roster first")
                return@secondary
            }
            if (!check.isChecked) {
                toast("Tick the out-of-band comparison first")
                return@secondary
            }
            if (RosterAdoptions.state.confirm(summary.rosterHashHex)) {
                store.appendAudit(
                    localActor(),
                    "roster_confirm",
                    "-",
                    summary.rosterHashHex.take(16),
                )
                status.text = "Roster confirmed · ${ReviewPolicy.shortHex(summary.rosterHashHex)}"
                status.setTextColor(GREEN)
                updateConfirmUi()
            } else {
                toast("Confirmation state expired; reload the roster")
            }
        }.apply { visibility = View.GONE }
        confirmButton = confirmView

        fun renderSummary(summary: RosterSummary?) {
            currentSummary = summary
            body.removeAllViews()
            body.addView(spacer(22))
            body.addView(sectionLabel("Roster"))
            body.addView(spacer(8))
            if (summary == null) {
                body.addView(text(
                    "No roster is stored for this room passphrase. If the vault was " +
                        "created before rosters existed, adopt this phone above; every " +
                        "other phone runs the same action.",
                    14f, MUTED,
                ))
                check.visibility = View.GONE
                confirmView.visibility = View.GONE
                return
            }
            body.addView(noticeCard(R.drawable.fw_card) {
                addView(FrostUi.detailRow(this@MainActivity, "Roster", ReviewPolicy.shortHex(summary.rosterHashHex)))
                addView(FrostUi.detailRow(this@MainActivity, "Threshold", "${summary.threshold} of ${summary.maxSigners}"))
                addView(FrostUi.detailRow(this@MainActivity, "Joined", if (summary.joined.isEmpty()) "\u2014" else summary.joined.joinToString(", ")))
                addView(FrostUi.detailRow(
                    this@MainActivity, "Missing",
                    if (summary.missing.isEmpty()) "none" else summary.missing.joinToString(", "),
                    if (summary.missing.isEmpty()) R.color.fw_text else R.color.fw_yellow,
                ))
            })
            body.addView(spacer(10))
            body.addView(listGroup(summary.slots.map { slot ->
                listRow(
                    title = "Slot ${slot.slot}",
                    subtitle = buildString {
                        if (slot.identityPubHex.isNotBlank()) append("Identity ${ReviewPolicy.shortHex(slot.identityPubHex)}\n")
                        append("Share ${ReviewPolicy.shortHex(slot.verifyingShareHex)}")
                    },
                    value = slot.shortFingerprint(),
                    badge = slot.slot.toString().padStart(2, '0'),
                    badgeStrong = slot.identityPubHex.isNotBlank(),
                )
            }))
            summary.missingMessage()?.let { message ->
                body.addView(spacer(10))
                body.addView(noticeCard(R.drawable.fw_card_warning) { addView(text(message, 13f, TEXT)) })
            }
            check.isChecked = false
            check.visibility = View.VISIBLE
            confirmView.visibility = View.VISIBLE
            updateConfirmUi()
        }

        fun loadRoster() {
            val ph = pass.text.toString()
            if (ph.length < 8) {
                toast("Enter the room passphrase (8+ characters)")
                return
            }
            if (!SecurityBridge.rosterAvailable()) {
                status.text = "Roster APIs are unavailable in this build (regenerated bindings missing)."
                status.setTextColor(DANGER)
                return
            }
            busy("Reading the roster…") {
                try {
                    val json = SecurityBridge.rosterState(store.stateDir, ph)
                    val summary = RosterSummary.parse(json)
                    main.post {
                        hideBusy()
                        if (summary != null) RosterAdoptions.state.begin(summary.rosterHashHex)
                        renderSummary(summary)
                        status.text = if (summary == null) {
                            "No roster yet for this passphrase."
                        } else {
                            "Roster loaded. Compare the fingerprints out of band."
                        }
                        status.setTextColor(if (summary == null) WARN else TEXT)
                    }
                } catch (t: Throwable) {
                    main.post {
                        hideBusy()
                        status.text = "Cannot read the roster: ${errText(t)}"
                        status.setTextColor(DANGER)
                    }
                }
            }
        }

        fun adoptThisDevice() {
            val ph = pass.text.toString()
            if (ph.length < 8) {
                toast("Enter the room passphrase (8+ characters)")
                return
            }
            if (!SecurityBridge.rosterAvailable()) {
                status.text = "Roster APIs are unavailable in this build (regenerated bindings missing)."
                status.setTextColor(DANGER)
                return
            }
            val local = Roles.signerIds(
                acc.participants,
                acc.participantRoles,
                store.localShareIds(),
            ).firstOrNull()
            if (local == null) {
                toast("No signing share on this device to adopt")
                return
            }
            val r = relay.text.toString().trim()
            authorizeSecrets("Adopt this device into the vault roster") {
                busy("Adopting this device…") {
                    try {
                        val identity = DeviceIdentity.ensure(store.stateDir)
                        val share = store.shareFor(local)
                        val json = SecurityBridge.rosterAdopt(
                            participant = local.toInt(),
                            roomPassphrase = ph,
                            relayUrl = r,
                            share = share,
                            identityHandle = identity.handle,
                            stateDir = store.stateDir,
                            timeoutSecs = 120L,
                        )
                        val summary = RosterSummary.parse(json)
                            ?: error("rosterAdopt returned an unreadable roster")
                        store.lockSecrets()
                        main.post {
                            hideBusy()
                            RosterAdoptions.state.begin(summary.rosterHashHex)
                            renderSummary(summary)
                            status.text = if (summary.missing.isEmpty()) {
                                "Adopted slot $local. Confirm the fingerprints."
                            } else {
                                "Adopted slot $local. Some devices are still missing."
                            }
                            status.setTextColor(if (summary.missing.isEmpty()) TEXT else WARN)
                            store.appendAudit(
                                localActor(),
                                "roster_adopt",
                                "-",
                                "slot=$local;roster=${summary.rosterHashHex.take(16)};" +
                                    "missing=${summary.missing.joinToString(",")}",
                            )
                        }
                    } catch (t: Throwable) {
                        store.lockSecrets()
                        main.post {
                            hideBusy()
                            val reason = errText(t)
                            val conflict = reason.contains("conflict", ignoreCase = true) ||
                                reason.contains("identity", ignoreCase = true)
                            status.text = if (conflict) {
                                "Identity conflict: nothing was rebound. $reason"
                            } else {
                                "Adoption failed: $reason"
                            }
                            status.setTextColor(DANGER)
                            FrostSheet(this@MainActivity)
                                .setTitle(if (conflict) "Identity conflict" else "Adoption failed")
                                .setMessage(
                                    if (conflict) {
                                        "This slot is already bound to a different device identity. " +
                                            "Nothing was rebound. Use the original device for that slot.\n\n$reason"
                                    } else {
                                        "$reason\n\nNothing was changed."
                                    },
                                )
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    }
                }
            }
        }

        render(page(title = "Device identities", backTo = {
            RosterAdoptions.state.cancelPending()
            showParticipants()
        }) {
            addView(text(
                "The roster binds each share to one phone's identity. Signing requests name " +
                    "these fingerprints, so a share copied to another phone is refused.",
                14f, MUTED,
            ))
            addView(spacer(18))
            addView(noticeCard(R.drawable.fw_card_muted) {
                addView(text("This phone", 12f, MUTED))
                addView(spacer(2))
                // Whole fingerprint, grouped: it is compared out of band.
                val fingerprint = try {
                    IdentityDisplay.short(DeviceIdentity.ensure(store.stateDir).fingerprint, groups = 64)
                } catch (_: Throwable) {
                    "Unavailable \u2014 rebuild with the new Rust core"
                }
                addView(text(fingerprint, 15f, TEXT, mono = true).apply {
                    setLineSpacing(0f, 1.35f)
                    setTextIsSelectable(true)
                })
                addView(spacer(6))
                addView(text(
                    "Public. Compare it with the other participants out of band.",
                    12f, MUTED,
                ))
            })
            addView(spacer(20))
            labelled("Relay", relay)
            addView(spacer(16))
            labelled("Room passphrase", pass)
            addView(spacer(20))
            addView(primary("Adopt this phone into the roster") { adoptThisDevice() })
            addView(spacer(10))
            addView(secondary("Load roster") { loadRoster() })
            addView(spacer(12))
            addView(status)
            addView(body)
            addView(check.apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
            })
            addView(confirmView.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8)
            })
            addView(spacer(20))
            addView(text(
                "Adoption is one-way: a slot already bound to another identity is never " +
                    "rebound. Missing phones must run the same action before they can sign.",
                12f, MUTED,
            ))
        })
    }

    private fun passStrength(p: String): Pair<String, Int> {
        var score = 0
        if (p.length >= 8) score++
        if (p.length >= 12) score++
        if (p.any { it.isDigit() } && p.any { it.isLetter() }) score++
        if (p.any { !it.isLetterOrDigit() }) score++
        return when {
            score <= 1 -> "Weak" to DANGER
            score == 2 -> "Fair" to WARN
            score == 3 -> "Good" to ACCENT
            else -> "Strong" to GREEN
        }
    }

    private fun exportShare(participantId: String) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val p1 = input("Passphrase (min 8 characters)", password = true)
        val p2 = input("Repeat passphrase", password = true)
        val meter = text("", 12f, MUTED)
        p1.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                if (s.isNullOrEmpty()) {
                    meter.text = ""
                } else {
                    val (label, color) = passStrength(s.toString())
                    meter.text = "Strength: $label"
                    meter.setTextColor(color)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        box.addView(p1)
        box.addView(spacer(8))
        box.addView(p2)
        box.addView(spacer(6))
        box.addView(meter)

        FrostSheet(this)
            .setTitle("Export participant $participantId")
            .setMessage(
                "The backup contains this participant's secret share. Treat it like cash; " +
                    "the passphrase cannot be recovered. The device lock is required to export.",
            )
            .setView(box)
            .setPositiveButton("Export") { _, _ ->
                val p = p1.text.toString()
                when {
                    p.length < 8 -> { toast("Passphrase must be at least 8 characters"); return@setPositiveButton }
                    p != p2.text.toString() -> { toast("Passphrases do not match"); return@setPositiveButton }
                }
                authorizeSecrets("Export participant $participantId") {
                    busy("Encrypting and verifying the backup…") {
                        try {
                            val text = store.exportPackage(participantId, p)
                            // Verify the backup round-trips before handing it to the user.
                            val blob = Base64.decode(
                                org.json.JSONObject(text).getString("share"),
                                Base64.NO_WRAP,
                            )
                            val restored = shareImport(blob, p)
                            val acc = store.account
                            val localKey = acc?.fvkHex?.take(64)
                            if (localKey == null || restored.groupKeyHex() != localKey) {
                                error("Backup verification failed: restored share does not match this vault.")
                            }
                            store.appendAudit(localActor(), "share_export", "-", "participant=$participantId")
                            store.lockSecrets()
                            main.post {
                                hideBusy()
                                pendingExportText = text
                                saveBackup.launch("zkf-participant-$participantId-backup.json")
                            }
                        } catch (t: Throwable) {
                            store.lockSecrets()
                            main.post { hideBusy(); showError("Export failed", t) }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSigning() {
        currentScreen = "signing"
        val acc = store.account
        val participants = acc?.participants ?: emptyList()
        val roles = acc?.participantRoles ?: emptyMap()
        val local = store.localShareIds()
        val localSigners = Roles.signerIds(participants, roles, local)
        val localAuditors = Roles.auditorIds(participants, roles, local)
        val threshold = acc?.threshold ?: 2
        val sessions = try {
            val arr = org.json.JSONArray(prefs().getString("signing_log", "[]"))
            (0 until arr.length()).map { arr.getJSONObject(it) }.reversed()
        } catch (_: Throwable) {
            emptyList()
        }
        render(page(title = L.t("signing")) {
            addView(text("${localSigners.size} of $threshold", 36f, if (localSigners.size >= threshold) WARN else TEXT, mono = true).apply {
                letterSpacing = -0.03f
            })
            addView(text("signing shares on this phone", 14f, MUTED))
            addView(spacer(12))
            addView(text(
                "Every signature is reviewed on the phone that signs, before its share is used. " +
                    "The other participants may be offline.",
                14f, MUTED,
            ))
            if (localAuditors.isNotEmpty()) {
                addView(spacer(12))
                addView(noticeCard(R.drawable.fw_card_warning) {
                    addView(text(
                        "Auditor ${localAuditors.joinToString(", ")} is view-only in this app and has no signing path.",
                        13f, TEXT,
                    ))
                })
            }
            deviceShareWarning()?.let { warning ->
                addView(spacer(12))
                addView(noticeCard(R.drawable.fw_card_warning) { addView(text(warning, 13f, TEXT)) })
            }
            addView(spacer(22))
            addView(primary("Co-sign a payment") { showDistributedSigning() })
            addView(spacer(8))
            addView(text("The signer starts waiting first; the phone that built the payment sends after.", 12f, MUTED).apply {
                gravity = Gravity.CENTER
            })
            if (!acc?.room.isNullOrEmpty()) {
                addView(spacer(22))
                labelled(
                    "Room id", text(FrostFormat.breakable(acc!!.room, 8), 13f, TEXT, mono = true),
                    action = inlineAction(L.t("copy"), "Copy room id") { copy(acc.room) },
                )
            }
            addView(spacer(22))
            addView(listGroup(listRow(
                title = "Roles and policy",
                subtitle = "Who may sign in this app",
                icon = R.drawable.users_24,
                onClick = { showRoles() },
            )))
            addView(spacer(22))
            addView(sectionLabel("Recent sessions"))
            addView(spacer(8))
            if (sessions.isEmpty()) {
                addView(text("No signing sessions on this phone yet.", 14f, MUTED))
            } else {
                addView(listGroup(sessions.take(10).map { o ->
                    listRow(
                        title = o.optString("status").replace('-', ' '),
                        subtitle = o.optString("time"),
                        value = o.optString("txid").take(8).ifEmpty { "\u2014" },
                        valueSub = "sighash " + o.optString("sighash").take(8),
                    )
                }))
            }
            addView(spacer(14))
            addView(text(Roles.DISCLAIMER, 12f, MUTED))
        })
    }

    private fun showSettings() {
        val acc = store.account
        val server = input("lightwalletd URL", mono = true).apply {
            setText(acc?.server ?: DEFAULT_SERVER)
        }
        render(navPage("settings", L.t("settings")) {
            if (acc != null) {
                val local = store.localShareIds()
                addView(sectionLabel("Vault"))
                addView(spacer(8))
                addView(listGroup(
                    listRow(
                        title = L.t("participants"),
                        subtitle = "${acc.threshold} of ${acc.participants.size} \u00b7 " +
                            if (local.isEmpty()) "no share on this phone" else "this phone: ${local.joinToString(", ")}",
                        icon = R.drawable.users_24,
                        onClick = { showParticipants() },
                    ),
                    listRow(
                        title = L.t("signing"),
                        subtitle = "Review-first co-signing",
                        icon = R.drawable.transaction_filled_24,
                        onClick = { showSigning() },
                    ),
                    listRow(
                        title = "Roles and audit log",
                        subtitle = "Application policy and its local log",
                        icon = R.drawable.chart_24,
                        onClick = { showRoles() },
                    ),
                    listRow(
                        title = "Device identities and roster",
                        subtitle = "Which phone holds which share",
                        icon = R.drawable.shield_24,
                        onClick = { showRoster() },
                    ),
                ))
                addView(spacer(24))
            }
            labelled(
                "Server", server,
                action = inlineAction("Test and save", "Test the server and save it") {
                    busy("Querying lightwalletd\u2026") {
                        try {
                            val info = walletServerInfo(server.text.toString().trim())
                            main.post {
                                hideBusy()
                                val newServer = server.text.toString().trim()
                                requireUserAuth("Change the network server") {
                                    val before = store.account?.server ?: ""
                                    store.account?.let { a -> store.saveAccount(a.copy(server = newServer)) }
                                    store.appendAudit(localActor(), "server_change", before, newServer)
                                    FrostSheet(this@MainActivity)
                                        .setTitle("lightwalletd")
                                        .setMessage("chain: ${info.chainName}\nversion: ${info.version}\nheight: ${info.blockHeight}\nserver: $newServer")
                                        .setPositiveButton("OK", null).show()
                                }
                            }
                        } catch (t: Throwable) {
                            main.post { hideBusy(); showError("Server unreachable", t) }
                        }
                    }
                },
                caption = "lightwalletd on testnet. Saving asks for the device lock and is logged.",
            )
            addView(spacer(24))
            val languages = listOf("en" to "EN", "kk" to "\u049A\u0410\u0417", "ru" to "\u0420\u0423\u0421")
            labelled(L.t("language"), segmented(
                languages.map { it.second },
                languages.indexOfFirst { it.first == L.lang }.coerceAtLeast(0),
                "Language",
            ) { i ->
                L.save(this@MainActivity, languages[i].first)
                showSettings()
            })
            addView(spacer(24))
            val currencies = listOf("" to "ZEC", "kzt" to "\u20B8 KZT", "usd" to "$ USD")
            labelled(L.t("currency"), segmented(
                currencies.map { it.second },
                currencies.indexOfFirst { it.first == fiatCurrency }.coerceAtLeast(0),
                "Currency",
            ) { i ->
                val code = currencies[i].first
                fiatCurrency = code
                prefs().edit().putString("fiat_currency", code).apply()
                if (code.isNotEmpty()) refreshRate()
            }, caption = "The rate comes from a public API, which sees your IP. Cached for 10 minutes.")
            addView(spacer(24))
            val themeLabels = listOf(L.t("theme_dark"), L.t("theme_light"), L.t("theme_system"))
            labelled(L.t("appearance"), segmented(
                themeLabels,
                Appearance.codes.indexOf(Appearance.current(this@MainActivity)).coerceAtLeast(0),
                "Appearance",
            ) { i ->
                // AppCompat updates the configuration; onConfigurationChanged rebuilds the
                // screen with the other colour set and comes back to Settings.
                Appearance.set(this@MainActivity, Appearance.codes[i])
            })
            addView(spacer(24))
            addView(sectionLabel("Security"))
            addView(spacer(8))
            addView(noticeCard(R.drawable.fw_card) {
                addView(text("Share protection", 12f, MUTED))
                addView(spacer(2))
                addView(text(sealModeLabel(), 14f, TEXT))
                addView(spacer(4))
                addView(text(sealHonestyLine(), 12f, MUTED))
                if (acc != null) {
                    addView(spacer(12))
                    addView(text("Group key", 12f, MUTED))
                    addView(spacer(2))
                    addView(text(FrostFormat.breakable(acc.fvkHex.take(64), 8), 13f, TEXT, mono = true))
                }
                addView(spacer(12))
                addView(text("This phone", 12f, MUTED))
                addView(spacer(2))
                addView(text(
                    DeviceIdentity.labelOrUnavailable(store.stateDir).removePrefix("Device identity "),
                    13f, TEXT, mono = true,
                ))
            })
            addView(spacer(24))
            addView(sectionLabel(L.t("about")))
            addView(spacer(8))
            addView(listGroup(
                listRow(
                    title = "How the vault works",
                    subtitle = "Shares, review-first signing, roles",
                    onClick = { showHowItWorks() },
                ),
                listRow(
                    title = "Diagnostics",
                    subtitle = "For developers",
                    onClick = { startActivity(Intent(this@MainActivity, DiagnosticsActivity::class.java)) },
                ),
            ))
            if (acc != null) {
                addView(spacer(28))
                addView(sectionLabel("Danger zone"))
                addView(spacer(8))
                addView(dangerOutline("Delete the vault from this phone") { confirmDelete() })
                addView(spacer(8))
                addView(text("Removes this phone's share and database. Asks for the device lock.", 12f, MUTED))
            }
            addView(spacer(24))
            addView(text("Testnet prototype. Never use it with real funds.", 12f, MUTED))
        })
    }

    private fun showHowItWorks() {
        currentScreen = "how"
        val back: () -> Unit = { if (store.hasWallet()) showSettings() else showWelcome() }
        render(page(title = "How the vault works", backTo = back) {
            addView(text(
                "The spending key exists only as shares. Any threshold of them authorizes a payment; " +
                    "no single phone, server or relay ever holds the whole key.",
                15f, MUTED,
            ))
            listOf(
                "Shares" to "Each participant keeps one share. A phone that holds as many shares as the " +
                    "threshold can move the funds alone; the app warns when this phone does. Keep one " +
                    "share per phone for a real vault.",
                "Review first" to "The phone that signs receives the PCZT, decodes it itself (recipient, " +
                    "amount, fee, outputs) and refuses unknown outputs. Nothing is signed before you " +
                    "approve, and each approval is used once.",
                "At rest" to "Each share is encrypted with Argon2id and XChaCha20 and sealed by the Android " +
                    "Keystore. Using, exporting or importing a share, deleting the vault and changing " +
                    "security settings all ask for the device lock.",
                "Roles" to "Director, accountant, backup and auditor are application policy. Any threshold " +
                    "of shares can still sign; an auditor only loses the signing path in this app. " +
                    "Enforcing roles in cryptography needs a policy key or a nested threshold, which is " +
                    "not implemented.",
                "Network" to "This build is testnet only. Never use it with real funds.",
            ).forEach { (heading, body) ->
                addView(spacer(22))
                addView(text(heading, 17f, TEXT, bold = true))
                addView(spacer(6))
                addView(text(body, 15f, MUTED))
            }
            addView(spacer(28))
            addView(primary("Got it") { back() })
        })
    }

    private fun confirmDelete() {
        FrostSheet(this)
            .setTitle("Delete the vault?")
            .setMessage("This device's share, wallet database and account will be destroyed.\n\nWithout an exported participant backup this vault cannot be restored from this device. Funds stay on-chain but become unreachable if fewer than two shares remain.\n\nThis cannot be undone. The device lock is required.")
            .setDestructiveButton("Delete forever") { _, _ ->
                requireUserAuth("Delete the vault from this device") {
                    store.forgetAll()
                    status = null
                    syncError = null
                    toast("Wallet deleted")
                    showWelcome()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun relayDefault(): String =
        getSharedPreferences("zkf_wallet", MODE_PRIVATE).getString("relay", "10.0.2.2:9735")
            ?: "10.0.2.2:9735"

    /**
     * The participant number this phone most likely is: its first local share
     * that may sign (never an auditor by default), else its first share, else 1.
     */
    private fun defaultParticipant(max: Int): Int {
        val account = store.account
        val ids = store.localShareIds()
        val local = ids.firstOrNull { id ->
            account == null || Roles.canSign(account.participants, account.participantRoles, id)
        } ?: ids.firstOrNull()
        return ((local?.toIntOrNull() ?: 1)).coerceIn(1, max)
    }

    /**
     * Equal pills in a row, one selected (secondary fill, accent stroke).
     * [onSelect] gets the index; the row repaints itself.
     */
    private fun segmented(
        labels: List<String>,
        selected: Int,
        description: String,
        mono: Boolean = false,
        onSelect: (Int) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var current = selected
        fun paint() {
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as TextView
                val on = i == current
                pill.isSelected = on
                pill.setTextColor(if (on) TEXT else MUTED)
                pill.typeface = if (mono) FrostUi.mono(this) else sans(on)
                pill.background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    if (on) { setColor(S2); setStroke(dp(1), ACCENT) } else { setColor(Color.TRANSPARENT); setStroke(dp(1), BORDER) }
                }
            }
        }
        labels.forEachIndexed { i, label ->
            row.addView(TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                contentDescription = "$description $label"
                setOnClickListener {
                    if (current != i) {
                        current = i
                        paint()
                        onSelect(i)
                    }
                }
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        paint()
        return row
    }

    /** A form label above its field, with an optional inline action on the right. */
    private fun LinearLayout.labelled(label: String, field: View, action: View? = null, caption: String? = null) {
        addView(if (action != null) rowBetween(sectionLabel(label), action) else sectionLabel(label))
        addView(spacer(8))
        addView(field)
        if (caption != null) {
            addView(spacer(6))
            addView(text(caption, 12f, MUTED))
        }
    }

    private fun showDistributed(initialN: Int = 3, initialT: Int = 2) {
        currentScreen = "distributed"
        val presets = listOf(3 to 2, 4 to 3, 5 to 3, 5 to 4)
        var shape = presets.indexOfFirst { it.first == initialN && it.second == initialT }.coerceAtLeast(0)
        val relay = input("host:port", mono = true).apply { setText(relayDefault()) }
        val pass = input("Same on every phone", password = true)
        var participant = defaultParticipant(presets[shape].first)
        val shapeNote = text("", 12f, MUTED)
        val participantBox = FrameLayout(this)
        val reasonLine = text("", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val waitNote = text("", 13f, TEXT)
        var startButton: View? = null
        fun blockedReason(): String? = when {
            relay.text.isNullOrBlank() -> "Enter the relay address"
            pass.text.length < 8 -> "The room passphrase needs at least 8 characters"
            else -> null
        }
        val update: () -> Unit = {
            val (n, t) = presets[shape]
            shapeNote.text = "Any $t of $n sign a payment; ${if (n - t == 1) "the other one" else "the other ${n - t}"} may stay offline."
            waitNote.text = "Start all $n phones within 3 minutes. The ceremony waits for every participant, " +
                "and each phone must pick a different number."
            val reason = blockedReason()
            reasonLine.text = reason ?: ""
            reasonLine.visibility = if (reason == null) View.GONE else View.VISIBLE
            startButton?.isEnabled = reason == null
        }
        fun participantRow() {
            val n = presets[shape].first
            participant = participant.coerceIn(1, n)
            participantBox.removeAllViews()
            participantBox.addView(segmented(
                (1..n).map { "%02d".format(it) }, participant - 1, "Participant", mono = true,
            ) { participant = it + 1 })
        }
        participantRow()
        onEdit(relay, pass, onChange = update)
        render(page(title = "Set up across phones") {
            addView(text(
                "Each phone makes its own secret share; no phone ever sees another's. The pieces " +
                    "sent to each participant are encrypted to that phone (X25519, HKDF, " +
                    "XChaCha20-Poly1305), so the relay sees only ciphertext.",
                14f, MUTED,
            ))
            addView(spacer(22))
            labelled("Vault shape", segmented(
                presets.map { (n, t) -> "$t of $n" }, shape, "Vault shape",
            ) {
                shape = it
                participantRow()
                update()
            })
            addView(spacer(6))
            addView(shapeNote)
            addView(spacer(20))
            labelled("This phone is participant", participantBox)
            addView(spacer(20))
            labelled("Relay", relay)
            addView(spacer(16))
            labelled("Room passphrase", pass, caption = "At least 8 characters, typed the same on every phone.")
            addView(spacer(18))
            addView(noticeCard(R.drawable.fw_card_muted) { addView(waitNote) })
            addView(spacer(22))
            addView(reasonLine)
            addView(spacer(8))
            startButton = primary("Start key ceremony") {
                if (blockedReason() != null) { update(); return@primary }
                val (initialN, initialT) = presets[shape]
                val p = participant
                val r = relay.text.toString().trim()
                val ph = pass.text.toString()
                if (!SecurityBridge.bootstrapAvailable()) {
                    FrostSheet(this@MainActivity)
                        .setTitle("Roster-bound DKG unavailable")
                        .setMessage(
                            "This build does not expose dkgRunAuthenticatedBootstrap " +
                                "(regenerated UniFFI bindings missing). Rebuild with the new " +
                                "Rust core. No legacy ceremony was run and nothing was signed.",
                        )
                        .setPositiveButton("OK", null)
                        .show()
                    return@primary
                }
                getSharedPreferences("zkf_wallet", MODE_PRIVATE).edit().putString("relay", r).apply()
                val run = {
                    status = null
                    syncError = null
                    busy("Key ceremony: waiting for all $initialN phones…") {
                        try {
                            val identity = DeviceIdentity.ensure(store.stateDir)
                            val share = SecurityBridge.dkgRunAuthenticatedBootstrap(
                                participant = p,
                                roomPassphrase = ph,
                                relayUrl = r,
                                maxSigners = initialN,
                                threshold = initialT,
                                identityHandle = identity.handle,
                                stateDir = store.stateDir,
                                timeoutSecs = 180L,
                            )
                            val room = distributedRoomId(ph)
                            val view = distributedVaultView(share, room)
                            val ua = fvkToUnifiedAddress(view.fvkHex)
                            var birthday = 0
                            var imported = false
                            try {
                                walletCreateDb(store.dbPath)
                                val va = walletImportVault(store.dbPath, view.fvkHex, "Distributed Vault", DEFAULT_SERVER)
                                birthday = va.birthdayHeight.toInt()
                                imported = true
                            } catch (_: Throwable) { }
                            val roster = try {
                                RosterSummary.parse(SecurityBridge.rosterState(store.stateDir, ph))
                            } catch (_: Throwable) {
                                null
                            }
                            val material = NewVaultMaterial(
                                shares = listOf(share),
                                participants = (1..initialN).map { "%02d".format(it) },
                                threshold = initialT,
                                fvkHex = view.fvkHex,
                                unifiedAddress = ua,
                                orchardAddressHex = view.orchardAddressHex,
                                birthday = birthday,
                                imported = imported,
                                distributed = true,
                                room = room,
                                primaryId = "%02d".format(p),
                            )
                            // The share is sealed only after a successful device auth.
                            main.post {
                                hideBusy()
                                val rosterHash = roster?.rosterHashHex
                                if (!rosterHash.isNullOrBlank()) {
                                    // Every participant was present in the bootstrap
                                    // ceremony; bind the confirmation to this hash.
                                    RosterAdoptions.state.begin(rosterHash)
                                    RosterAdoptions.state.confirm(rosterHash)
                                    toast("Roster ${ReviewPolicy.shortHex(rosterHash)}")
                                }
                                commitNewVault(material)
                            }
                        } catch (t: Throwable) {
                            main.post {
                                hideBusy()
                                showError("Key ceremony failed", t)
                            }
                        }
                    }
                }
                if (store.hasWallet()) {
                    FrostSheet(this@MainActivity)
                        .setTitle("Replace existing vault?")
                        .setMessage("This removes the local shares, database and account on this device. Export a backup of the old vault first if you plan to move funds.")
                        .setDestructiveButton("Replace") { _, _ ->
                            requireUserAuth("Replace the existing vault") {
                                store.forgetAll()
                                run()
                            }
                        }
                        .setNegativeButton("Cancel", null).show()
                } else run()
            }
            addView(startButton)
            addView(spacer(10))
            addView(secondary("Co-sign a payment") { showDistributedSigning() })
            addView(spacer(24))
            // Developer path, folded away: a vault without identities is refused by the signer.
            val legacy = noticeCard(R.drawable.fw_card_danger) {
                addView(text("Legacy key ceremony (no roster)", 14f, DANGER, bold = true))
                addView(spacer(4))
                addView(text(
                    "The old ceremony: no device identity, no roster. Review-first signing " +
                        "refuses such a vault. For local diagnostics only.",
                    13f, TEXT,
                ))
                addView(spacer(12))
                addView(dangerOutline("Run legacy ceremony") {
                    val (initialN, initialT) = presets[shape]
                    val p = participant
                    val r = relay.text.toString().trim()
                    val ph = pass.text.toString()
                    if (ph.length < 8) { toast("Passphrase must be at least 8 characters"); return@dangerOutline }
                    FrostSheet(this@MainActivity)
                        .setTitle("Legacy DKG (no roster)")
                        .setMessage(
                            "This creates a vault without identity bindings. It cannot be " +
                                "used with the review-first signer and it replaces the current vault.",
                        )
                        .setDestructiveButton("Run legacy DKG") { _, _ ->
                            getSharedPreferences("zkf_wallet", MODE_PRIVATE).edit().putString("relay", r).apply()
                            runLegacyDkg(p, r, ph, initialN, initialT)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
            }.apply { visibility = View.GONE }
            addView(inlineAction("Developer options", "Show developer options") {
                legacy.visibility = if (legacy.visibility == View.GONE) View.VISIBLE else View.GONE
            }.apply { setPadding(0, dp(10), dp(12), dp(10)); setTextColor(MUTED) })
            addView(spacer(6))
            addView(legacy)
        })
        update()
    }

    /**
     * Developer/diagnostics only: the pre-roster DKG. Vaults created here have no
     * identity bindings and are refused by the review-first signer.
     */
    private fun runLegacyDkg(participant: Int, relay: String, pass: String, n: Int, t: Int) {
        status = null
        syncError = null
        val run: () -> Unit = {
            busy("Legacy DKG: waiting for all $n participants…") {
                try {
                    val share = dkgRun(
                        participant.toUShort(), pass, relay, 180u,
                        n.toUShort(), t.toUShort(),
                    )
                    val room = distributedRoomId(pass)
                    val view = distributedVaultView(share, room)
                    val ua = fvkToUnifiedAddress(view.fvkHex)
                    var birthday = 0
                    var imported = false
                    try {
                        walletCreateDb(store.dbPath)
                        val va = walletImportVault(store.dbPath, view.fvkHex, "Legacy Vault", DEFAULT_SERVER)
                        birthday = va.birthdayHeight.toInt()
                        imported = true
                    } catch (_: Throwable) { }
                    val material = NewVaultMaterial(
                        shares = listOf(share),
                        participants = (1..n).map { "%02d".format(it) },
                        threshold = t,
                        fvkHex = view.fvkHex,
                        unifiedAddress = ua,
                        orchardAddressHex = view.orchardAddressHex,
                        birthday = birthday,
                        imported = imported,
                        distributed = true,
                        room = room,
                        primaryId = "%02d".format(participant),
                    )
                    main.post { hideBusy(); commitNewVault(material) }
                } catch (e: Throwable) {
                    main.post {
                        hideBusy()
                        showError("Legacy DKG failed", e)
                    }
                }
            }
        }
        if (store.hasWallet()) {
            FrostSheet(this@MainActivity)
                .setTitle("Replace existing vault?")
                .setMessage("This removes the local shares, database and account on this device.")
                .setDestructiveButton("Replace") { _, _ ->
                    requireUserAuth("Replace the existing vault") {
                        store.forgetAll()
                        run()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            run()
        }
    }

    private fun showDistributedSigning() {
        currentScreen = "distributed_signing"
        val acc = store.account
        val participants = acc?.participants ?: emptyList()
        val roles = acc?.participantRoles ?: emptyMap()
        val local = store.localShareIds()
        val localSigners = Roles.signerIds(participants, roles, local)
        val localAuditors = Roles.auditorIds(participants, roles, local)
        val relay = input("host:port", mono = true).apply { setText(relayDefault()) }
        val pass = input("Same as on the other phones", password = true)
        var signAs = localSigners.firstOrNull()
        val reasonLine = text("", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        // Filled by beginSignerPeek when waiting ends without a request.
        val out = text("", 13f, TEXT, mono = true)
        val outCard = noticeCard(R.drawable.fw_card_danger) {
            addView(text("Last attempt", 12f, MUTED))
            addView(spacer(4))
            addView(out)
        }.apply { visibility = View.GONE }
        out.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                val t = e?.toString().orEmpty()
                outCard.visibility = if (t.isBlank()) View.GONE else View.VISIBLE
                outCard.setBackgroundResource(
                    if (t.startsWith("FAILED")) R.drawable.fw_card_danger else R.drawable.fw_card_muted,
                )
                out.setTextColor(if (t.startsWith("FAILED")) DANGER else TEXT)
            }
        })
        var waitButton: View? = null
        fun blockedReason(): String? = when {
            signAs == null -> "This phone has no share that may sign"
            relay.text.isNullOrBlank() -> "Enter the relay address"
            pass.text.length < 8 -> "Enter the room passphrase (8 or more characters)"
            else -> null
        }
        val update: () -> Unit = {
            val reason = blockedReason()
            reasonLine.text = reason ?: ""
            reasonLine.visibility = if (reason == null) View.GONE else View.VISIBLE
            waitButton?.isEnabled = reason == null
        }
        onEdit(relay, pass, onChange = update)

        render(page(title = "Co-sign a payment") {
            addView(text(
                "Wait for the request from the phone that built the payment. This phone decodes " +
                    "the transaction and shows you recipient, amount, fee and outputs; no share " +
                    "is used before you approve.",
                14f, MUTED,
            ))
            addView(spacer(22))
            labelled("Relay", relay)
            addView(spacer(16))
            labelled(
                "Room passphrase", pass,
                action = inlineAction("Room id", "Show the room id to compare") {
                    val ph = pass.text.toString()
                    if (ph.isEmpty()) { toast("Enter the room passphrase first"); return@inlineAction }
                    val room = distributedRoomId(ph)
                    FrostSheet(this@MainActivity)
                        .setTitle("Room id")
                        .setMessage("Compare this id on both phones. It is derived from the passphrase and is the only thing the relay sees.\n\n$room")
                        .setPositiveButton("Copy") { _, _ -> copy(room) }
                        .setNegativeButton("Close", null)
                        .show()
                },
            )
            addView(spacer(20))
            when {
                localSigners.size > 1 -> labelled("Sign as", segmented(
                    localSigners.map { "$it \u00b7 ${roleFor(it)}" }, 0, "Sign as participant",
                ) { signAs = localSigners[it] })
                localSigners.size == 1 -> {
                    addView(sectionLabel("Signs as"))
                    addView(spacer(6))
                    addView(text("Participant ${localSigners[0]} \u00b7 ${roleFor(localSigners[0])}", 15f, TEXT))
                }
                else -> addView(noticeCard(R.drawable.fw_card_warning) {
                    addView(text(
                        if (localAuditors.isNotEmpty()) {
                            "This phone holds only auditor share ${localAuditors.joinToString(", ")}: it can " +
                                "view the vault but has no signing path."
                        } else {
                            "This phone holds no signing share for this vault."
                        },
                        13f, TEXT,
                    ))
                })
            }
            addView(spacer(22))
            addView(reasonLine)
            addView(spacer(8))
            waitButton = primary("Wait for a request") {
                if (blockedReason() != null) { update(); return@primary }
                beginSignerPeek(
                    signAs!!.toInt(),
                    relay.text.toString().trim(),
                    pass.text.toString(),
                    out,
                )
            }
            addView(waitButton)
            addView(spacer(8))
            addView(text("Start waiting here first, then send the request from the other phone.", 12f, MUTED).apply {
                gravity = Gravity.CENTER
            })
            addView(spacer(14))
            addView(outCard)
            addView(spacer(14))
            addView(noticeCard(R.drawable.fw_card_muted) {
                addView(rowBetween(
                    text("This phone's identity", 12f, MUTED),
                    inlineAction("Roster", "Device identities and roster") { showRoster() }.apply {
                        setPadding(dp(12), 0, 0, 0)
                    },
                ))
                addView(spacer(4))
                addView(text(
                    DeviceIdentity.labelOrUnavailable(store.stateDir).removePrefix("Device identity "),
                    13f, TEXT, mono = true,
                ))
                addView(spacer(6))
                addView(text(
                    "Requests name this fingerprint. Compare it with the other participants, " +
                        "out of band, before you approve anything.",
                    12f, MUTED,
                ))
            })
            addView(spacer(14))
            addView(text(
                "Building a payment instead? Use Send. Starting a session needs a confirmed " +
                    "roster; without one the request is refused.",
                12f, MUTED,
            ))
            addView(spacer(8))
            addView(text(Roles.DISCLAIMER, 12f, MUTED))
        })
        update()
    }

    // ---------- review-first distributed signer ----------

    private data class SignerContext(
        val participant: Int,
        val shareId: String,
        val relay: String,
        val passphrase: String,
        val request: SignRequestData,
    )

    private fun beginSignerPeek(
        participant: Int,
        relay: String,
        passphrase: String,
        out: TextView,
        timeoutSecs: Long = 120L,
    ) {
        val acc = store.account ?: return toast("No vault")
        val localId = "%02d".format(participant)
        if (!store.localShareIds().contains(localId)) {
            toast("Participant $localId has no share on this device")
            return
        }
        if (!acc.participants.contains(localId)) {
            toast("Participant $localId is not part of this vault")
            return
        }
        if (!Roles.canSign(acc.participants, acc.participantRoles, localId)) {
            toast("Participant $localId is an auditor on this device and cannot sign")
            return
        }
        if (passphrase.length < 8) {
            toast("Enter the room passphrase (8+ characters)")
            return
        }

        authorizeSecrets("Receive the signing request") {
            busy("Waiting for a signing request…") {
                var peekError: Throwable? = null
                var request: SignRequestData? = null
                try {
                    request = store.withShare(localId) { share ->
                        SecurityBridge.peek(
                            participant, passphrase, relay, share, store.stateDir, timeoutSecs,
                        )
                    }
                } catch (t: Throwable) {
                    peekError = t
                }
                // The share is no longer needed once the request is in memory.
                store.lockSecrets()

                val req = request
                if (req == null) {
                    main.post {
                        hideBusy()
                        out.text = "FAILED: ${errText(peekError ?: IllegalStateException("no request"))}"
                    }
                    return@busy
                }

                val ctx = SignerContext(participant, localId, relay, passphrase, req)
                val view = try {
                    SecurityBridge.inspect(req.pczt, inspectionKey(acc), vaultAddressForInspection(acc))
                } catch (t: Throwable) {
                    signerContext = ctx
                    main.post { hideBusy(); showSignerInspectionFailed(ctx, errText(t)) }
                    return@busy
                }
                signerContext = ctx
                SigningApprovals.state.clear()
                main.post { hideBusy(); showSignerReview(ctx, view) }
            }
        }
    }

    private fun showSignerReview(ctx: SignerContext, view: SignerTxViewData) {
        currentScreen = "signer_review"
        val acc = store.account
        val decision = ReviewPolicy.evaluate(
            view = view,
            expectedAkHex = acc?.fvkHex?.take(64) ?: "",
            vaultAddress = vaultAddressForInspection(acc),
            requestIntentHashHex = ctx.request.intentHashHex,
        )
        val extraReasons = mutableListOf<String>()
        if (ctx.request.vaultAkHex.isNotBlank() &&
            !ctx.request.vaultAkHex.equals(view.vaultAkHex, ignoreCase = true)
        ) {
            extraReasons += "The request names a vault key that differs from the inspected transaction."
        }
        if (ctx.request.intentHashHex.isBlank()) {
            extraReasons += "The request carries no intent hash, so it cannot be bound to this approval."
        }
        if (ctx.request.threshold > 0 && ctx.request.threshold != (acc?.threshold ?: 0)) {
            extraReasons += "The request threshold does not match this vault's threshold."
        }
        val model = SignerReviewMapping.model(
            view = view,
            request = ctx.request,
            decision = decision,
            extraRefusals = extraReasons,
            expectedAkHex = acc?.fvkHex?.take(64) ?: "",
            vaultAddress = vaultAddressForInspection(acc),
            threshold = acc?.threshold ?: 0,
            participants = acc?.participants?.size ?: 0,
            requesterRole = if (ctx.request.initiator > 0) roleFor("%02d".format(ctx.request.initiator)) else null,
            deviceFingerprint = DeviceIdentity.current()?.let { IdentityDisplay.short(it.fingerprint) },
        )
        // The model can only add refusals; the old rule must still hold.
        val canApprove = decision.canApprove && extraReasons.isEmpty() && model.canApprove

        render(ReviewScreen.build(
            this,
            if (canApprove) model else model.copy(refusals = model.refusals.ifEmpty { listOf("The request is incomplete.") }),
            onBack = { confirmAbandonSignerRequest() },
            onReject = { promptReject(ctx) },
            onApprove = { if (canApprove) approveSignerRequest(ctx, view) },
            footnote = ReviewPolicy.IRREVERSIBLE_WARNING,
        ))
    }

    private fun showSignerInspectionFailed(ctx: SignerContext, reason: String) {
        currentScreen = "signer_review"
        render(page(title = "Review payment", backTo = { confirmAbandonSignerRequest() }) {
            addView(noticeCard(R.drawable.fw_card_danger) {
                addView(text("This phone will not sign", 15f, DANGER, bold = true))
                addView(spacer(6))
                addView(text(
                    "The transaction could not be decoded here, so this phone cannot show what it " +
                        "would sign. Approval is disabled.",
                    13f, TEXT,
                ))
                addView(spacer(6))
                addView(text(reason, 12f, DANGER, mono = true))
            })
            addView(spacer(18))
            addView(noticeCard(R.drawable.fw_card) {
                addView(FrostUi.detailRow(this@MainActivity, "Request", ReviewPolicy.shortHex(ctx.request.requestId)))
                addView(FrostUi.detailRow(this@MainActivity, "From", "participant %02d".format(ctx.request.initiator)))
                addView(FrostUi.detailRow(this@MainActivity, "Threshold", ctx.request.threshold.toString()))
                addView(FrostUi.detailRow(this@MainActivity, "PCZT size", "${ctx.request.pczt.size} bytes"))
            })
            addView(spacer(22))
            addView(primary("Reject request") { promptReject(ctx) })
            addView(spacer(10))
            addView(secondary("Back") { confirmAbandonSignerRequest() })
        })
    }

    private fun approveSignerRequest(ctx: SignerContext, view: SignerTxViewData) {
        val acc = store.account
        val decision = ReviewPolicy.evaluate(
            view = view,
            expectedAkHex = acc?.fvkHex?.take(64) ?: "",
            vaultAddress = vaultAddressForInspection(acc),
            requestIntentHashHex = ctx.request.intentHashHex,
        )
        if (!decision.canApprove) {
            toast(decision.reasons.firstOrNull() ?: "This request cannot be approved")
            return
        }
        if (!ctx.request.intentHashHex.equals(view.intentHashHex, ignoreCase = true)) {
            toast("Intent hash mismatch — refusing to approve")
            return
        }

        // Memory only, single use, expires after five minutes.
        SigningApprovals.state.remember(
            view.intentHashHex, view.recipient, view.amountZat, view.feeZat,
        )
        authorizeSecrets("Sign transaction") {
            val approved = SigningApprovals.state.consume(
                view.intentHashHex, view.recipient, view.amountZat, view.feeZat,
            )
            if (!approved) {
                toast("Approval expired or the transaction changed. Review it again.")
                SigningApprovals.state.clear()
                return@authorizeSecrets
            }
            busy("Sending your approval and signature share…") {
                try {
                    val result = store.withShare(ctx.shareId) { share ->
                        SecurityBridge.commit(
                            ctx.participant,
                            ctx.passphrase,
                            ctx.relay,
                            share,
                            ctx.request.requestId,
                            view.intentHashHex,
                            store.stateDir,
                            180L,
                        )
                    }
                    store.lockSecrets()
                    logSigning(
                        view.sighashHex,
                        if (result.isBlank()) "committed" else result,
                        "remote-approved",
                    )
                    main.post {
                        hideBusy()
                        signerContext = null
                        showSignerApproved(ctx, view, result)
                    }
                } catch (t: Throwable) {
                    store.lockSecrets()
                    main.post {
                        hideBusy()
                        showError("Signing failed", t) { showSignerReview(ctx, view) }
                    }
                }
            }
        }
    }

    private fun promptReject(ctx: SignerContext) {
        FrostSheet(this)
            .setTitle("Reject this request?")
            .setMessage(
                "The initiator is told that this device refused to sign. " +
                    "No signature share is produced.",
            )
            .setDestructiveButton("Reject") { _, _ -> rejectSignerRequest(ctx, "rejected by signer") }
            .setNegativeButton("Keep reviewing", null)
            .show()
    }

    private fun rejectSignerRequest(ctx: SignerContext, reason: String) {
        SigningApprovals.state.clear()
        val run: () -> Unit = {
            busy("Rejecting the request…") {
                try {
                    store.withShare(ctx.shareId) { share ->
                        SecurityBridge.reject(
                            ctx.participant,
                            ctx.passphrase,
                            ctx.relay,
                            ctx.request.requestId,
                            reason,
                            store.stateDir,
                        )
                    }
                    store.lockSecrets()
                    main.post {
                        hideBusy()
                        signerContext = null
                        toast("Request rejected")
                        showDistributedSigning()
                    }
                } catch (t: Throwable) {
                    store.lockSecrets()
                    // Fail closed: the initiator will time out; nothing was signed.
                    main.post {
                        hideBusy()
                        signerContext = null
                        toast("Rejected locally; relay message failed: ${errText(t)}")
                        showDistributedSigning()
                    }
                }
            }
        }
        if (store.isUnlocked()) {
            run()
        } else {
            authorizeSecrets("Reject the signing request") { run() }
        }
    }

    private fun confirmAbandonSignerRequest() {
        val ctx = signerContext
        if (ctx == null) {
            showDistributedSigning()
            return
        }
        FrostSheet(this)
            .setTitle("Leave without approving?")
            .setMessage("Leaving this screen rejects the request. No share is used.")
            .setDestructiveButton("Reject and close") { _, _ ->
                rejectSignerRequest(ctx, "closed by signer without approval")
            }
            .setNegativeButton("Keep reviewing", null)
            .show()
    }

    private fun showSignerApproved(ctx: SignerContext, view: SignerTxViewData, result: String) {
        currentScreen = "signer_done"
        render(page(title = "Signed", backTo = { showDistributedSigning() }) {
            addView(iconCircle(R.drawable.fw_check_16, GREEN, 56).apply {
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            })
            addView(spacer(16))
            addView(text("Your signature share was sent", 20f, TEXT, bold = true))
            addView(spacer(6))
            addView(text(
                "The phone that built the payment can now combine the threshold and broadcast. " +
                    "This phone cannot broadcast on its own.",
                14f, MUTED,
            ))
            addView(spacer(22))
            addView(text(FrostFormat.zec(view.amountZat) + " ZEC", 32f, TEXT, mono = true).apply { letterSpacing = -0.03f })
            if (view.recipient.isNotBlank()) {
                addView(spacer(14))
                addView(FrostUi.addressText(this@MainActivity, view.recipient))
            }
            addView(spacer(18))
            addView(noticeCard(R.drawable.fw_card) {
                addView(FrostUi.detailRow(this@MainActivity, "Fee", FrostFormat.zec(view.feeZat) + " ZEC"))
                addView(FrostUi.detailRow(this@MainActivity, "Request", ReviewPolicy.shortHex(ctx.request.requestId)))
                if (result.isNotBlank()) addView(FrostUi.detailRow(this@MainActivity, "Result", ReviewPolicy.shortHex(result, 12, 8)))
            })
            addView(spacer(24))
            addView(primary("Done") { showDistributedSigning() })
            addView(spacer(10))
            addView(secondary(L.t("history")) { showHistory() })
        })
    }

    private fun askDistributedPass(prop: PcztProposal) {
        val pass = input("Room passphrase", password = true)
        FrostSheet(this)
            .setTitle("Distributed 2-of-3 signing")
            .setMessage(
                "The second signer must be waiting on the Signing screen with the same " +
                    "passphrase. That device will inspect this transaction and approve or " +
                    "reject it; this device asks for the device lock before using its share.",
            )
            .setView(pass)
            .setPositiveButton("Start") { _, _ -> signDistributed(prop, pass.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun signDistributed(prop: PcztProposal, pass: String) {
        val acc = store.account ?: return toast("No vault")
        val slot = Roles.signerIds(
            acc.participants,
            acc.participantRoles,
            store.localShareIds(),
        ).firstOrNull() ?: return toast("No signing share on this device (auditor shares cannot sign)")
        val participant = slot.toIntOrNull() ?: return toast("Bad participant id")
        val relay = relayDefault()

        // Signer inspection is a hard precondition, exactly as for local signing.
        if (inspectedProposalOrRefuse(prop) == null) return

        // Pure, fail-closed preconditions. The bridge check comes first so a
        // stale build never falls back to the legacy blind start.
        val roster = try {
            if (SecurityBridge.rosterAvailable()) {
                RosterSummary.parse(SecurityBridge.rosterState(store.stateDir, pass))
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        val identityFingerprint = try {
            DeviceIdentity.ensure(store.stateDir).fingerprint
        } catch (_: Throwable) {
            null
        }
        val check = SigningPreconditions.initiator(
            pczt = prop.pczt,
            spends = prop.spends.size,
            bridgeAvailable = SecurityBridge.pcztStartAvailable(),
            identityFingerprint = identityFingerprint,
            roster = roster,
            ownSlot = slot,
            confirmedRosterHash = RosterAdoptions.state.confirmedHash(),
        )
        if (check is InitiatorCheck.Refused) {
            FrostSheet(this)
                .setTitle("Roster-bound signing refused")
                .setMessage(check.reason)
                .setPositiveButton("OK", null)
                .show()
            return
        }

        authorizeSecrets("Sign distributed transaction") {
            showProgress(SigningStage.WAITING_FOR_SIGNERS, approvals = 1)
            busy("Waiting for the other signers to review and approve…", quiet = true) {
                try {
                    val identity = DeviceIdentity.ensure(store.stateDir)
                    val share = store.shareFor(slot)
                    val sig = SecurityBridge.distributedSignStartPczt(
                        participant = participant,
                        roomPassphrase = pass,
                        relayUrl = relay,
                        pczt = prop.pczt,
                        share = share,
                        identityHandle = identity.handle,
                        stateDir = store.stateDir,
                        timeoutSecs = 180L,
                        threshold = acc.threshold,
                    )
                    // Several own spends may share one alpha; Rust accepts them
                    // only when every own alpha is identical and returns the
                    // aggregated signature for that randomizer. Applying it to
                    // each action re-verifies against that action's rk.
                    var pczt = prop.pczt
                    for (spend in prop.spends) {
                        pczt = applySpendSignature(
                            pczt,
                            prop.sighashHex,
                            spend.actionIndex,
                            sig,
                            spend.pool,
                        )
                    }
                    store.lockSecrets()
                    main.post {
                        hideBusy()
                        showProgress(SigningStage.PROVING, approvals = acc.threshold)
                        busy("Creating the Halo 2 proof…", quiet = true) {
                            try {
                                val tx = proveAndExtract(pczt)
                                lastTx = tx.txBytes
                                lastTxid = tx.txidHex
                                logSigning(prop.sighashHex, tx.txidHex, "distributed-roster")
                                main.post { hideBusy(); showProgress(SigningStage.READY, approvals = acc.threshold) }
                            } catch (t: Throwable) {
                                main.post {
                                    hideBusy()
                                    showProgress(SigningStage.PROVING, approvals = acc.threshold, failed = humanError(t))
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    store.lockSecrets()
                    main.post {
                        hideBusy()
                        showProgress(SigningStage.WAITING_FOR_SIGNERS, approvals = 1, failed = errText(t) + " \u00b7 nothing was signed")
                    }
                }
            }
        }
    }

    // ---------- operations ----------

    private fun refreshStatus() {
        if (store.account == null) return
        io.execute {
            val st = try { walletStatus(store.dbPath) } catch (_: Throwable) { null }
            main.post { if (st != null && isShowingDashboard()) { status = st } }
        }
    }

    private fun isShowingDashboard(): Boolean = true

    private fun doSync() {
        val acc = store.account ?: return
        busy("Syncing with testnet lightwalletd…") {
            try {
                if (!acc.imported || acc.unifiedAddress.isEmpty()) {
                    val va = walletImportVault(store.dbPath, acc.fvkHex, "Frost Wallet", acc.server)
                    store.saveAccount(acc.copy(unifiedAddress = va.unifiedAddress, birthday = va.birthdayHeight.toInt(), imported = true))
                }
                val st = walletSync(store.dbPath, acc.server)
                main.post {
                    hideBusy()
                    // Same bookkeeping as the quiet sync: a manual sync that works
                    // clears the error line left by an earlier failed attempt.
                    syncError = null
                    status = st
                    saveStatus(st)
                    showDashboard(autoSync = false)
                }
            } catch (t: Throwable) {
                main.post {
                    hideBusy()
                    showError("Sync failed", t, retry = { doSync() })
                }
            }
        }
    }

    private fun logSigning(sighash: String, txid: String, status: String) {
        val prefs = getSharedPreferences("zkf_wallet", MODE_PRIVATE)
        val arr = try { org.json.JSONArray(prefs.getString("signing_log", "[]")) } catch (_: Throwable) { org.json.JSONArray() }
        arr.put(org.json.JSONObject().apply {
            put("time", fmt.format(Date()))
            put("sighash", sighash.take(16))
            put("txid", txid.take(16))
            put("status", status)
        })
        prefs.edit().putString("signing_log", arr.toString(2)).apply()
    }

    // ---------- device authentication & sealed secrets ----------

    /**
     * App-level gate for operations that do not touch the share itself
     * (delete, roles, server change). The sensitive action runs only in
     * `onAuthorized`.
     */
    private fun requireUserAuth(reason: String, onAuthorized: () -> Unit) {
        BiometricGate.authenticate(
            this,
            title = "Confirm it's you",
            subtitle = "Authorize: $reason",
            cipher = null,
            onAuthorized = { onAuthorized() },
            onFailure = { showAuthFailure(it) },
        )
    }

    private fun showAuthFailure(message: String) {
        FrostSheet(this)
            .setTitle("Authorization failed")
            .setMessage("$message\n\nNothing was changed.")
            .setPositiveButton("OK", null)
            .show()
    }

    /**
     * Unlocks the wrap secret (and therefore the local shares) after device
     * authentication. On API 30+ the Keystore key itself is auth-bound, so the
     * OS enforces the gate; on API 24–29 the app-level prompt is the gate and
     * the limitation is documented.
     */
    private fun authorizeSecrets(reason: String, onReady: () -> Unit) {
        when (store.sealMode()) {
            WalletStore.SealMode.NONE -> onReady()

            WalletStore.SealMode.LEGACY -> BiometricGate.authenticate(
                this,
                "Confirm it's you",
                "Authorize: $reason",
                null,
                onAuthorized = {
                    try {
                        store.unlockLegacy()
                    } catch (t: Throwable) {
                        handleSealError(t, reason, onReady)
                        return@authenticate
                    }
                    // Existing legacy vault on API 30+: offer a one-time re-seal
                    // with the device-lock-bound key after a successful auth.
                    if (AuthSealer.supported() && !prefs().getBoolean("reseal_skipped", false)) {
                        offerReseal(reason, onReady)
                    } else {
                        onReady()
                    }
                },
                onFailure = { showAuthFailure(it) },
            )

            WalletStore.SealMode.AUTH -> {
                val iv = store.authIv()
                if (iv == null) {
                    showAuthFailure(
                        "The protected vault key is unreadable. Restore a participant backup.",
                    )
                    return
                }
                val cipher = try {
                    AuthSealer.decryptCipher(iv)
                } catch (t: Throwable) {
                    handleSealError(t, reason, onReady)
                    return
                }
                BiometricGate.authenticate(
                    this,
                    "Confirm it's you",
                    "Authorize: $reason",
                    cipher,
                    onAuthorized = { unlocked ->
                        val use = unlocked ?: cipher
                        try {
                            store.unlockWithAuthCipher(use)
                        } catch (t: Throwable) {
                            handleSealError(t, reason, onReady)
                            return@authenticate
                        }
                        retireLegacySealAfterProvenUnlock(onReady)
                    },
                    onFailure = { showAuthFailure(it) },
                )
            }
        }
    }

    /**
     * Creates the seal for a brand-new vault/import. On API 30+ this returns an
     * auth-bound encrypt cipher (already unlocked by the prompt); on older
     * devices it returns null after the app-level gate.
     */
    private fun authorizeNewSeal(
        reason: String,
        onReady: (Cipher?) -> Unit,
        onFailed: () -> Unit,
    ) {
        if (store.sealMode() != WalletStore.SealMode.NONE) {
            authorizeSecrets(reason) { onReady(null) }
            return
        }
        if (!AuthSealer.supported()) {
            BiometricGate.authenticate(
                this,
                "Confirm it's you",
                "Authorize: $reason",
                null,
                onAuthorized = { onReady(null) },
                onFailure = { showAuthFailure(it); onFailed() },
            )
            return
        }
        val cipher = try {
            AuthSealer.encryptCipher()
        } catch (t: Throwable) {
            showAuthFailure(KeystorePolicy.message(KeystorePolicy.classify(t)))
            onFailed()
            return
        }
        BiometricGate.authenticate(
            this,
            "Protect the new share",
            "Authorize: $reason",
            cipher,
            onAuthorized = { unlocked -> onReady(unlocked ?: cipher) },
            onFailure = { showAuthFailure(it); onFailed() },
        )
    }

    /**
     * Fail-closed handling of Keystore errors. Never deletes shares: falls back
     * to the retained legacy seal when possible, otherwise asks for a restore.
     */
    private fun handleSealError(t: Throwable, reason: String, onRecovered: () -> Unit) {
        val status = KeystorePolicy.classify(t)
        // The legacy copy can only rescue us if we are not already using it.
        val legacyUsable = store.hasLegacySeal() &&
            store.sealMode() != WalletStore.SealMode.LEGACY
        when (KeystorePolicy.action(status, legacyUsable)) {
            RecoveryAction.RETRY_AUTH -> {
                val builder = FrostSheet(this)
                    .setTitle("Device lock required")
                    .setMessage(KeystorePolicy.message(status))
                    .setPositiveButton("Retry") { _, _ -> authorizeSecrets(reason, onRecovered) }
                    .setNegativeButton("Cancel", null)
                if (legacyUsable) {
                    builder.setNeutralButton("Use legacy copy") { _, _ ->
                        try {
                            store.unlockLegacy()
                        } catch (e: Throwable) {
                            showAuthFailure(KeystorePolicy.message(KeystorePolicy.classify(e)))
                            return@setNeutralButton
                        }
                        offerReseal(reason, onRecovered)
                    }
                }
                builder.show()
            }

            RecoveryAction.USE_LEGACY_SEAL -> FrostSheet(this)
                .setTitle("Protected key unavailable")
                .setMessage(
                    KeystorePolicy.message(status) + "\n\nA legacy sealed copy is still on this " +
                        "device. Continue with it? It is weaker (not bound to the screen lock); " +
                        "re-sealing with the current device lock is offered next.",
                )
                .setPositiveButton("Continue") { _, _ ->
                    try {
                        store.unlockLegacy()
                    } catch (e: Throwable) {
                        showAuthFailure(KeystorePolicy.message(KeystorePolicy.classify(e)))
                        return@setPositiveButton
                    }
                    offerReseal(reason, onRecovered)
                }
                .setNegativeButton("Cancel", null)
                .show()

            RecoveryAction.RESTORE_BACKUP -> FrostSheet(this)
                .setTitle("Vault key unusable")
                .setMessage(
                    KeystorePolicy.message(status) +
                        "\n\nShares were not deleted. Restore a participant backup " +
                        "(Participants → Add / import participant share) to continue on this device.",
                )
                .setPositiveButton("OK", null)
                .show()

            RecoveryAction.WAIT_AND_RETRY -> FrostSheet(this)
                .setTitle("Device lock locked out")
                .setMessage(KeystorePolicy.message(status))
                .setPositiveButton("Retry") { _, _ -> authorizeSecrets(reason, onRecovered) }
                .setNegativeButton("Cancel", null)
                .show()

            else -> showAuthFailure(KeystorePolicy.message(status))
        }
    }

    /** Re-binds the (already unlocked) wrap secret to the current device lock. */
    private fun offerReseal(reason: String, onDone: () -> Unit) {
        if (!AuthSealer.supported()) {
            onDone()
            return
        }
        val cipher = try {
            AuthSealer.encryptCipher()
        } catch (t: Throwable) {
            prefs().edit().putBoolean("reseal_skipped", true).apply()
            showAuthFailure(
                "The vault stays on the legacy seal. " +
                    KeystorePolicy.message(KeystorePolicy.classify(t)),
            )
            onDone()
            return
        }
        BiometricGate.authenticate(
            this,
            "Protect the vault again",
            "Authorize: re-seal with your device lock",
            cipher,
            onAuthorized = { unlocked ->
                val use = unlocked ?: cipher
                try {
                    store.migrateToAuth(use)
                    prefs().edit().putBoolean("reseal_skipped", false).apply()
                } catch (_: Throwable) {
                    prefs().edit().putBoolean("reseal_skipped", true).apply()
                    toast("Could not re-seal; continuing with the legacy seal")
                }
                onDone()
            },
            onFailure = { message ->
                prefs().edit().putBoolean("reseal_skipped", true).apply()
                showAuthFailure(message)
                onDone()
            },
        )
    }

    /**
     * Retires the retained non-auth sealed copy once the auth-bound key has
     * actually decrypted a local share on this device.
     *
     * Until this proof exists the legacy copy is kept (recovery). Only the
     * sealed wrap value is deleted — never a share file.
     */
    private fun retireLegacySealAfterProvenUnlock(onDone: () -> Unit) {
        if (!store.hasLegacySeal() || store.sealMode() != WalletStore.SealMode.AUTH) {
            onDone()
            return
        }
        io.execute {
            val proven = try {
                val first = store.localShareIds().firstOrNull() ?: error("no local share")
                store.shareFor(first)
                true
            } catch (_: Throwable) {
                false
            }
            if (proven) {
                val removed = store.removeLegacySealBestEffort()
                if (removed) {
                    store.markLegacySealRemoved()
                    store.appendAudit(
                        localActor(),
                        "legacy_seal_retired",
                        "-",
                        "protected unlock decrypted a share",
                    )
                }
            }
            main.post { onDone() }
        }
    }

    private fun sealModeLabel(): String {
        if (!store.hasWallet()) return "no vault"
        return when (store.sealMode()) {
            WalletStore.SealMode.AUTH -> "device-lock bound Keystore key"
            WalletStore.SealMode.LEGACY -> "legacy app seal (device lock required by the app only)"
            WalletStore.SealMode.NONE -> "no sealed shares"
        }
    }

    private fun sealHonestyLine(): String {
        if (!store.hasWallet()) return "No vault on this device."
        return when (store.sealMode()) {
            WalletStore.SealMode.AUTH -> when {
                store.hasLegacySeal() ->
                    "Legacy non-auth copy still present: code with app-sandbox access could " +
                        "bypass the OS-enforced key. It is removed automatically after the " +
                        "protected key successfully decrypts a share."

                store.legacySealRemovalRecorded() ->
                    "Legacy copy removed after a successful protected unlock. OS enforcement " +
                        "now covers the only local wrap secret."

                else -> "Only the device-lock bound key protects the local shares."
            }

            WalletStore.SealMode.LEGACY ->
                "No OS-enforced key on this vault: the device lock is enforced by the app " +
                    "prompt only. Re-seal after a successful unlock to strengthen it."

            WalletStore.SealMode.NONE -> "No sealed shares are present."
        }
    }

    // ---------- UI helpers ----------

    private fun navPage(
        current: String,
        title: String,
        onRefresh: (() -> Unit)? = null,
        body: LinearLayout.() -> Unit,
    ): View {
        currentScreen = current
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        ll.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(title, 28f, TEXT, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (onRefresh != null) {
                addView(TextView(this@MainActivity).apply {
                    text = "\u21bb"
                    textSize = 22f
                    setTextColor(MUTED)
                    contentDescription = "Sync now"
                    setPadding(dp(14), dp(2), dp(4), dp(2))
                    setOnClickListener { onRefresh() }
                })
            }
        })
        ll.addView(spacer(12))
        ll.body()
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(ll)
        }
        tabScroll = scroll
        val content: View
        if (onRefresh != null) {
            val srl = SwipeRefreshLayout(this).apply {
                setColorSchemeColors(TEXT)
                setProgressBackgroundColorSchemeColor(S2)
                setOnRefreshListener {
                    isRefreshing = true
                    onRefresh()
                }
                addView(scroll)
            }
            swipe = srl
            content = srl
        } else {
            swipe = null
            content = scroll
        }
        root.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))
        root.addView(bottomNav(current), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return root
    }

    private fun bottomNav(current: String): View {
        // Floating pill tab bar (design: Home artboard).
        val outer = FrameLayout(this).apply {
            setPadding(dp(16), dp(6), dp(16), dp(12))
            setBackgroundColor(BG)
            // Let the pill's shadow fall into the padding. Clipped to the padding
            // box, it showed as square grey corners under the pill on the light theme.
            clipToPadding = false
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.fw_nav_bar)
            elevation = dp(3).toFloat()
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val entries = listOf(
            Triple("wallet", L.t("wallet"), R.drawable.wallet_24),
            Triple("history", L.t("history"), R.drawable.transaction_filled_24),
            Triple("send", L.t("send"), R.drawable.arrow_out_24),
            Triple("settings", L.t("settings"), R.drawable.settings_filled_24),
        )
        entries.forEach { (key, label, icon) ->
            val selected = key == current
            val item = TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 1
                typeface = sans(selected)
                setTextColor(if (selected) TEXT else MUTED)
                setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
                setCompoundDrawableTintList(
                    android.content.res.ColorStateList.valueOf(if (selected) TEXT else MUTED),
                )
                compoundDrawablePadding = dp(3)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                if (selected) {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(999).toFloat()
                        setColor(S2)
                    }
                }
                foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(TEXT, 0x22)),
                    null,
                    GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setColor(TEXT) },
                )
                setOnClickListener {
                    when (key) {
                        "wallet" -> showDashboard()
                        "history" -> showHistory()
                        "send" -> showSend()
                        "settings" -> showSettings()
                    }
                }
            }
            bar.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        outer.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return outer
    }

    private fun rule(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        setBackgroundColor(HAIR)
    }

    /** Sentence-case caption above a group (the design drops all-caps labels). */
    private fun sectionLabel(s: String): View = TextView(this).apply {
        text = s
        textSize = 13f
        typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_medium)
        setTextColor(MUTED)
    }

    private fun ledgerChip(label: String): View = TextView(this).apply {
        text = label
        textSize = 12f
        typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_medium)
        setTextColor(MUTED)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        setBackgroundResource(R.drawable.fw_chip_outline)
    }

    private fun bonePrimary(label: String, icon: Int? = null, onClick: () -> Unit): View =
        primary(label, icon, onClick)

    private fun showAddress(address: String) {
        if (address.isEmpty()) return
        FrostSheet(this)
            .setTitle("Unified address")
            .setView(FrostUi.addressText(this, address))
            .setPositiveButton(L.t("copy")) { _, _ -> copy(address) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun page(
        back: Boolean = true,
        title: String,
        backTo: (() -> Unit)? = null,
        body: LinearLayout.() -> Unit,
    ): View {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        if (back) {
            ll.addView(ImageView(this).apply {
                setImageResource(R.drawable.fw_back_24)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = "Back"
                setOnClickListener { (backTo ?: { showDashboard() })() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginStart = -dp(12)
                bottomMargin = dp(4)
            })
        }
        ll.addView(text(title, 28f, TEXT, bold = true))
        ll.addView(spacer(12))
        ll.body()
        return ScrollView(this).apply {
            setBackgroundColor(BG)
            isVerticalScrollBarEnabled = false
            addView(ll)
        }
    }

    private fun sans(bold: Boolean): android.graphics.Typeface? =
        ResourcesCompat.getFont(this, if (bold) R.font.geist_semibold else R.font.geist_regular)

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false, mono: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = maxOf(size, 12f)
            setTextColor(color)
            typeface = if (mono) FrostUi.mono(this@MainActivity) else sans(bold)
            if (mono) fontFeatureSettings = "tnum"
            setLineSpacing(0f, 1.2f)
        }

    private fun spacer(h: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(h))
    }

    private fun states(enabled: Int, disabled: Int) = android.content.res.ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(disabled, enabled),
    )

    /** Inverted pill (light on dark): the one main action of a screen. */
    private fun primary(label: String, icon: Int? = null, onClick: () -> Unit): View =
        MaterialButton(this).apply {
            text = label
            textSize = 15f
            typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_semibold)
            setTextColor(states(INK, MUTED))
            backgroundTintList = states(ACCENT, S2)
            cornerRadius = dp(26)
            insetTop = 0
            insetBottom = 0
            isAllCaps = false
            if (icon != null) {
                setIconResource(icon)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconPadding = dp(8)
                iconTint = states(INK, MUTED)
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52),
            )
        }

    /** Filled grey pill. Callers that mark a choice as selected recolour its stroke. */
    private fun secondary(label: String, icon: Int? = null, onClick: () -> Unit): View =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            textSize = 14f
            typeface = ResourcesCompat.getFont(this@MainActivity, R.font.geist_semibold)
            setTextColor(states(TEXT, MUTED))
            isAllCaps = false
            strokeWidth = dp(1)
            strokeColor = android.content.res.ColorStateList.valueOf(S2)
            backgroundTintList = states(S2, CARD)
            cornerRadius = dp(26)
            insetTop = 0
            insetBottom = 0
            if (icon != null) {
                setIconResource(icon)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconPadding = dp(8)
                iconTint = android.content.res.ColorStateList.valueOf(TEXT)
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52),
            )
        }

    private fun rowBetween(a: View, b: View): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(a, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun input(hint: String, password: Boolean = false, mono: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            setBackgroundResource(R.drawable.fw_field)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            textSize = 15f
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            // After inputType: a password type resets the typeface to monospace.
            typeface = if (mono) FrostUi.mono(this@MainActivity) else sans(false)
        }

    /**
     * Runs [work] on the io thread while touches and Back are blocked.
     * [quiet]: draw nothing, because the screen underneath (the payment
     * progress) already shows what is happening; [message] is announced.
     */
    private fun busy(message: String, quiet: Boolean = false, work: () -> Unit) {
        if (overlay != null) return
        val box = if (quiet) View(this).apply {
            contentDescription = message
            announceForAccessibility(message)
        } else FrameLayout(this).apply {
            // Dimmed screen with one floating card: spinner and what is happening.
            setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(BG, 0xD9))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundResource(R.drawable.fw_card)
                setPadding(dp(24), dp(22), dp(24), dp(20))
                addView(ProgressBar(this@MainActivity).apply {
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(TEXT)
                }, LinearLayout.LayoutParams(dp(28), dp(28)))
                addView(text(message, 14f, TEXT).apply {
                    gravity = Gravity.CENTER
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
            }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
                leftMargin = dp(40); rightMargin = dp(40)
            })
        }
        overlay = box
        container.addView(box, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        box.isClickable = true
        io.execute {
            try {
                work()
            } catch (t: Throwable) {
                main.post {
                    hideBusy()
                    FrostSheet(this@MainActivity)
                        .setTitle("Operation failed")
                        .setMessage(humanError(t))
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun hideBusy() {
        overlay?.let { container.removeView(it) }
        overlay = null
    }

    private fun copy(s: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Zcash", s))
        toast("Copied · clears in 60 s")
        main.postDelayed({
            val current = cm.primaryClip?.getItemAt(0)?.text?.toString()
            if (current == s) {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }, 60_000)
    }

    /**
     * A short notice in the Fold style: a raised pill above the tab bar that fades out.
     * Replaces the platform toast, which cannot be styled. TalkBack reads it aloud.
     */
    private fun toast(s: String) {
        if (!::noticeLayer.isInitialized) return
        main.removeCallbacks(hideNotice)
        noticeView?.let { noticeLayer.removeView(it) }
        val pill = TextView(this).apply {
            text = s
            setTextColor(TEXT)
            textSize = 14f
            typeface = sans(false)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setBackgroundResource(R.drawable.fw_toast)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            elevation = dp(6).toFloat()
            alpha = 0f
            translationY = dp(8).toFloat()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        noticeLayer.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = dp(24)
            rightMargin = dp(24)
            bottomMargin = dp(96)
        })
        noticeView = pill
        pill.animate().alpha(1f).translationY(0f).setDuration(160).start()
        pill.announceForAccessibility(s)
        main.postDelayed(hideNotice, if (s.length > 60) 4_000L else 2_600L)
    }

    private fun dismissNotice() {
        val pill = noticeView ?: return
        noticeView = null
        pill.animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(160)
            .withEndAction { noticeLayer.removeView(pill) }.start()
    }

    /** Strip UniFFI's `vN=` error-variant prefix from display strings. */
    private fun errText(t: Throwable): String {
        val raw = t.message ?: t.toString()
        return raw.replace(Regex("\\bv\\d+="), "").ifBlank { raw }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    /** Zatoshi as the plain decimal the amount field accepts ("1.25"). */
    private fun zecInput(zat: Long): String =
        String.format(java.util.Locale.US, "%.8f", zat / 1e8).trimEnd('0').trimEnd('.')

    private fun zec(zat: Long): String {
        val neg = zat < 0
        val a = kotlin.math.abs(zat)
        val s = String.format(Locale.US, "%.8f", a / 1e8).trimEnd('0').trimEnd('.')
        return (if (neg) "-" else "") + s + " ZEC"
    }

    private fun qrBitmap(content: String): Bitmap? = try {
        val size = 600
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
        }
        bmp
    } catch (_: Throwable) { null }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val KEY_SCREEN = "screen"
        const val KEY_SCROLL = "scroll"
        /** A Zcash memo field holds 512 bytes. */
        const val MEMO_MAX_BYTES = 512
        /** Fee assumed before the proposal exists; the review shows the real one. */
        const val SEND_FEE_ESTIMATE_ZAT = 10_000L
        /** Invoice notes are kept short so the ZIP-321 link still fits a QR code. */
        const val INVOICE_MEMO_MAX_CHARS = 64
        /** An Orchard full viewing key is 96 bytes. */
        const val FVK_HEX_CHARS = 192
    }

    // Design tokens: fw_* colours (res/values/colors.xml, docs/design/DESIGN_SYSTEM.md).
    private fun token(id: Int): Int = androidx.core.content.ContextCompat.getColor(this, id)
    private val BG by lazy { token(R.color.fw_bg) }
    private val CARD by lazy { token(R.color.fw_s1) }
    private val S2 by lazy { token(R.color.fw_s2) }
    private val TEXT by lazy { token(R.color.fw_text) }
    private val MUTED by lazy { token(R.color.fw_text2) }
    private val ACCENT by lazy { token(R.color.fw_accent) }
    private val GREEN by lazy { token(R.color.fw_green) }
    private val WARN by lazy { token(R.color.fw_yellow) }
    private val DANGER by lazy { token(R.color.fw_red) }
    private val BORDER by lazy { token(R.color.fw_border) }
    private val BONE by lazy { token(R.color.fw_accent) }
    private val INK by lazy { token(R.color.fw_on_accent) }
    private val HAIR by lazy { token(R.color.fw_s3) }
}
