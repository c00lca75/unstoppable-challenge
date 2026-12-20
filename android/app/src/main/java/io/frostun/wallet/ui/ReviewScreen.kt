package io.frostun.wallet.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.frostun.wallet.R

/**
 * "Review payment" (canvas artboard Review): the signer's last look before
 * its share is used.
 *
 * Layout: header (back, title, "2 of 3") · requester · exact amount ·
 * recipient card (full receiver, strong ends, memo) · details card · warnings ·
 * either "Checked on this phone" or a red refusal card · outputs · technical
 * details · irreversibility note · bottom bar.
 * When [ReviewModel.canApprove] is false there is no Approve button at all:
 * the only action is Reject.
 */
object ReviewScreen {

    fun build(
        ctx: Context,
        m: ReviewModel,
        onBack: () -> Unit,
        onReject: () -> Unit,
        onApprove: () -> Unit,
        footnote: String? = null,
        title: String = "Review payment",
        approveLabel: String? = "Approve and sign",
        rejectLabel: String = "Reject",
        refusedLabel: String = "Reject request",
        notice: String? = null,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FrostUi.color(ctx, R.color.fw_bg))
        }
        root.addView(header(ctx, m, title, onBack), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = FrostUi.dp(ctx, 20f)
            setPadding(p, FrostUi.dp(ctx, 6f), p, FrostUi.dp(ctx, 20f))
        }
        val scroll = ScrollView(ctx).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Requester
        if (m.requester != null) {
            val who = StringBuilder("Requested by ").append(m.requester)
            m.requesterFingerprint?.let { who.append("\ndevice ").append(FrostFormat.groupHex(it, maxGroups = 2)) }
            content.addView(FrostUi.caption(ctx, who))
        } else {
            content.addView(FrostUi.caption(ctx, "Built on this phone"))
        }

        // Amount
        content.addView(FrostUi.amount(ctx, m.amountZat, sizeSp = 38f), lp(ctx, top = 14f))

        // Recipient
        val to = FrostUi.card(ctx)
        to.addView(row(ctx, FrostUi.caption(ctx, "To \u00b7 ${m.recipientKind}"), FrostUi.caption(ctx, "check first and last 6")))
        to.addView(FrostUi.addressText(ctx, m.recipient), lp(ctx, top = 8f))
        if (m.memo != null) {
            val memo = if (m.memo.isEmpty()) "empty" else m.memo
            to.addView(FrostUi.body(ctx, "Memo: $memo").apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }, lp(ctx, top = 8f))
        }
        content.addView(to, lp(ctx, top = 14f))

        // Details
        val details = FrostUi.card(ctx)
        details.addView(FrostUi.detailRow(ctx, "Network", m.network))
        details.addView(FrostUi.detailRow(ctx, "Fee", FrostFormat.zec(m.feeZat) + " ZEC"))
        details.addView(FrostUi.detailRow(ctx, "Total from the vault", m.totalLabel))
        details.addView(FrostUi.detailRow(ctx, "Change to vault", m.changeLabel))
        details.addView(FrostUi.detailRow(ctx, "Pool", m.pool))
        details.addView(FrostUi.detailRow(ctx, "Spends", m.spendsLabel))
        details.addView(FrostUi.detailRow(ctx, "Outputs", m.outputsLabel))
        content.addView(details, lp(ctx, top = 10f))

        // Warnings never block, but they sit above the decision.
        if (m.warnings.isNotEmpty()) {
            val warn = FrostUi.card(ctx, FrostUi.CardStyle.WARNING)
            warn.addView(FrostUi.body(ctx, "Look closer").apply {
                typeface = FrostUi.sansSemibold(ctx)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(FrostUi.color(ctx, R.color.fw_yellow))
            })
            for (w in m.warnings) warn.addView(FrostUi.body(ctx, w).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }, lp(ctx, top = 5f))
            content.addView(warn, lp(ctx, top = 10f))
        }

        // What this phone can do about it (e.g. "the other signers are on their phones").
        if (notice != null) {
            val n = FrostUi.card(ctx, FrostUi.CardStyle.MUTED)
            n.addView(FrostUi.body(ctx, notice).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) })
            content.addView(n, lp(ctx, top = 10f))
        }

        // Checks or refusal
        if (m.canApprove) {
            val checks = FrostUi.card(ctx, FrostUi.CardStyle.MUTED)
            checks.addView(FrostUi.body(ctx, "Checked on this phone").apply {
                typeface = FrostUi.sansSemibold(ctx)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            for (c in m.checks) checks.addView(checkLine(ctx, c, R.color.fw_green), lp(ctx, top = 5f))
            checks.addView(FrostUi.monoText(ctx, "intent " + m.intentShort, 11f, secondary = true), lp(ctx, top = 8f))
            content.addView(checks, lp(ctx, top = 10f))
        } else {
            val refuse = FrostUi.card(ctx, FrostUi.CardStyle.DANGER)
            refuse.addView(FrostUi.body(ctx, "This phone will not sign").apply {
                typeface = FrostUi.sansSemibold(ctx)
                setTextColor(FrostUi.color(ctx, R.color.fw_red))
            })
            val reasons = m.refusals.ifEmpty { listOf("The request is incomplete.") }
            for (r in reasons) refuse.addView(FrostUi.body(ctx, r).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }, lp(ctx, top = 6f))
            for (u in m.unknownOutputs) refuse.addView(FrostUi.monoText(ctx, u, 11f).apply {
                setTextColor(FrostUi.color(ctx, R.color.fw_red))
            }, lp(ctx, top = 6f))
            content.addView(refuse, lp(ctx, top = 10f))
        }

        // Every output, as decoded here.
        if (m.outputs.isNotEmpty()) {
            val outs = FrostUi.card(ctx)
            outs.addView(FrostUi.caption(ctx, "Outputs \u00b7 ${m.outputs.size}"))
            m.outputs.forEachIndexed { i, o ->
                outs.addView(FrostUi.monoText(ctx, "${i + 1}. $o", 12f, secondary = true), lp(ctx, top = 6f))
            }
            content.addView(outs, lp(ctx, top = 10f))
        }

        if (m.technical.isNotEmpty()) {
            val tech = FrostUi.card(ctx)
            tech.addView(FrostUi.caption(ctx, "Technical details"))
            for ((k, v) in m.technical) tech.addView(FrostUi.detailRow(ctx, k, v).apply {
                (getChildAt(1) as? TextView)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            content.addView(tech, lp(ctx, top = 10f))
        }

        if (footnote != null) content.addView(FrostUi.caption(ctx, footnote), lp(ctx, top = 14f))

        root.addView(bottomBar(ctx, m, onReject, onApprove, approveLabel, rejectLabel, refusedLabel),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return root
    }

    private fun header(ctx: Context, m: ReviewModel, title: String, onBack: () -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(FrostUi.dp(ctx, 8f), FrostUi.dp(ctx, 12f), FrostUi.dp(ctx, 16f), FrostUi.dp(ctx, 6f))
        val back = ImageView(ctx).apply {
            setImageResource(R.drawable.fw_back_24)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Back"
            isClickable = true
            isFocusable = true
            setOnClickListener { onBack() }
        }
        addView(back, LinearLayout.LayoutParams(FrostUi.dp(ctx, 44f), FrostUi.dp(ctx, 44f)))
        addView(FrostUi.body(ctx, title).apply {
            typeface = FrostUi.sansSemibold(ctx)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(FrostUi.chip(ctx, m.signatureLabel, mono = true))
    }

    /**
     * Approve only when the model allows it and there is an approve action;
     * otherwise a single button that leaves ([refusedLabel] when refused,
     * [rejectLabel] when this phone simply cannot act).
     */
    private fun bottomBar(
        ctx: Context,
        m: ReviewModel,
        onReject: () -> Unit,
        onApprove: () -> Unit,
        approveLabel: String?,
        rejectLabel: String,
        refusedLabel: String,
    ): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = FrostUi.dp(ctx, 16f)
            setPadding(p, FrostUi.dp(ctx, 12f), p, FrostUi.dp(ctx, 20f))
            background = GradientDrawable().apply { setColor(FrostUi.color(ctx, R.color.fw_bg)) }
            when {
                m.canApprove && approveLabel != null -> {
                    addView(FrostUi.secondaryButton(ctx, rejectLabel) { onReject() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(FrostUi.primaryButton(ctx, approveLabel) { onApprove() },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 2f).apply { marginStart = FrostUi.dp(ctx, 10f) })
                }
                m.canApprove -> addView(FrostUi.secondaryButton(ctx, rejectLabel) { onReject() },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                else -> addView(FrostUi.primaryButton(ctx, refusedLabel) { onReject() },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }

    private fun checkLine(ctx: Context, text: String, colorRes: Int): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.fw_check_16)
            setColorFilter(FrostUi.color(ctx, colorRes))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(FrostUi.dp(ctx, 16f), FrostUi.dp(ctx, 16f)))
        addView(FrostUi.body(ctx, text).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = FrostUi.dp(ctx, 8f) })
    }

    private fun row(ctx: Context, left: View, right: View): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(right)
    }

    private fun lp(ctx: Context, top: Float) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = FrostUi.dp(ctx, top) }
}
