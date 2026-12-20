package io.frostun.wallet

import android.os.Bundle
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import uniffi.frost_core_prototype.Share
import uniffi.frost_core_prototype.Session
import uniffi.frost_core_prototype.Signer
import uniffi.frost_core_prototype.chooseViewingMaterial
import uniffi.frost_core_prototype.runDkg
import java.util.concurrent.Executors

/**
 * Low-level diagnostic screen for the Rust FROST core (Route E baseline).
 * Kept so the DKG/sign primitives can be exercised independently of the wallet.
 * Test-only: no seed, no real funds, no network.
 */
class DiagnosticsActivity : AppCompatActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var tvState: TextView
    private lateinit var tvOut: TextView
    private var dkgShares: List<Share>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.setProperty("jna.library.path", applicationInfo.nativeLibraryDir)
        setContentView(R.layout.activity_main)
        tvState = findViewById(R.id.tv_state)
        tvOut = findViewById(R.id.tv_out)
        applyFonts(findViewById(R.id.root))
        findViewById<MaterialButton>(R.id.btn_dkg).setOnClickListener { runTask("DKG") { doDkg() } }
        findViewById<MaterialButton>(R.id.btn_vault).setOnClickListener { runTask("VAULT") { doVault() } }
        findViewById<MaterialButton>(R.id.btn_sign).setOnClickListener { runTask("FROST sign") { doSign() } }
    }

    /**
     * Geist in code: android:fontFamily="@font/…" in XML is ignored before API 26,
     * and minSdk is 24. Buttons and the title are semibold, the output mono.
     */
    private fun applyFonts(root: ViewGroup) {
        val regular = ResourcesCompat.getFont(this, R.font.geist_regular)
        val semibold = ResourcesCompat.getFont(this, R.font.geist_semibold)
        val mono = ResourcesCompat.getFont(this, R.font.geist_mono_regular)
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i) as? TextView ?: continue
            v.typeface = when {
                v is MaterialButton || i == 0 -> semibold
                v.id == R.id.tv_out -> mono
                else -> regular
            }
        }
    }

    private fun ensureShares(): List<Share> {
        val existing = dkgShares
        if (existing != null) return existing
        val shares = runDkg(listOf(1.toUShort(), 2.toUShort(), 3.toUShort()))
        dkgShares = shares
        return shares
    }

    private fun doDkg(): String {
        val shares = runDkg(listOf(1.toUShort(), 2.toUShort(), 3.toUShort()))
        dkgShares = shares
        val keys = shares.map { it.groupKeyHex() }
        return buildString {
            appendLine("participants: ${shares.size}, threshold: 2")
            shares.forEachIndexed { i, s ->
                appendLine("  share[$i]  id=${s.identifier()}  groupKey=${s.groupKeyHex().take(24)}…")
            }
            appendLine("all group keys identical: ${keys.toSet().size == 1}")
            appendLine("ak = ${keys.first()}")
            appendLine()
            appendLine("Each share is an opaque Rust object; the secret never enters Kotlin.")
        }
    }

    private fun doVault(): String {
        val shares = ensureShares()
        val v = chooseViewingMaterial(shares[0].groupKeyHex())
        return buildString {
            appendLine("Orchard FullViewingKey = ak ‖ nk ‖ rivk:")
            appendLine("  ${v.fvkHex}")
            appendLine("Orchard address (raw 43-byte hex):")
            appendLine("  ${v.orchardAddressHex}")
        }
    }

    private fun doSign(): String {
        val shares = ensureShares()
        val alpha = "01" + "00".repeat(31)
        val msg = "07".repeat(32)

        val session = Session(msg, alpha, shares[0])
        val s0 = Signer(shares[0])
        val s1 = Signer(shares[1])
        val c0 = s0.commit()
        val c1 = s1.commit()
        val pkg = session.buildPackage(listOf(c0, c1))
        val sh0 = s0.signWithAlpha(pkg, alpha)
        val sh1 = s1.signWithAlpha(pkg, alpha)
        val v0 = s0.verifyShare(pkg, sh0, shares[0].verifyingShareHex(), alpha)
        val v1 = s1.verifyShare(pkg, sh1, shares[1].verifyingShareHex(), alpha)
        val sig = session.aggregate(pkg, listOf(sh0, sh1))
        val rk = session.randomizedGroupKeyHex()
        val ok = session.verifyFinal(sig, rk)
        return buildString {
            appendLine("2-of-3 FROST, real RedPallas threshold signature")
            appendLine("verifyShare(signer0) = $v0")
            appendLine("verifyShare(signer1) = $v1")
            appendLine("aggregated signature = ${sig.size} bytes")
            appendLine("final signature verifies under rk: $ok")
            appendLine("rk = ${rk.take(24)}…")
            appendLine()
            appendLine(if (ok && v0 && v1) "RESULT: PASS" else "RESULT: FAIL")
        }
    }

    private fun runTask(label: String, body: () -> String) {
        tvState.text = "Running $label in Rust…"
        tvState.setTextColor(getColor(R.color.fw_text2))
        exec.execute {
            val t0 = System.currentTimeMillis()
            try {
                val out = body()
                runOnUiThread {
                    tvOut.text = "[$label] OK in ${System.currentTimeMillis() - t0} ms\n\n$out"
                    tvState.text = "$label done"
                    tvState.setTextColor(getColor(R.color.fw_green))
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    tvOut.text = "[$label] ERROR\n\n${t.message}\n\n${t.stackTraceToString().take(1500)}"
                    tvState.text = "$label failed"
                    tvState.setTextColor(getColor(R.color.fw_red))
                }
            }
        }
    }
}
