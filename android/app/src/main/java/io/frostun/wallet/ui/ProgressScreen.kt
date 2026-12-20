package io.frostun.wallet.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import io.frostun.wallet.R

/**
 * "Payment" progress (canvas artboard Signing progress): approvals → FROST
 * signature → Halo 2 proof → broadcast → mined, as a vertical stepper.
 * Steps come from [SigningSteps.of]; rebuild the view when the stage changes.
 * The step in progress has a slowly turning ring. While work runs there may be
 * no buttons at all ([primary] null): the [note] says what is happening.
 */
object ProgressScreen {

    class Action(val label: String, val onClick: () -> Unit)

    fun build(
        ctx: Context,
        amountZat: Long,
        recipient: String,
        feeZat: Long,
        steps: List<ProgressStep>,
        txidHex: String?,
        primary: Action?,
        secondary: Action? = null,
        onCopyTxid: ((String) -> Unit)? = null,
        note: String? = null,
        memo: String? = null,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FrostUi.color(ctx, R.color.fw_bg))
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = FrostUi.dp(ctx, 20f)
            setPadding(p, FrostUi.dp(ctx, 20f), p, FrostUi.dp(ctx, 20f))
        }
        root.addView(ScrollView(ctx).apply { addView(content) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        content.addView(FrostUi.monoText(ctx, "\u2212" + FrostFormat.zec(amountZat) + " ZEC", 34f).apply { letterSpacing = -0.03f })
        content.addView(FrostUi.monoText(
            ctx,
            (if (recipient.isBlank()) "" else "to " + FrostFormat.shortAddress(recipient) + " \u00b7 ") +
                "fee " + FrostFormat.zec(feeZat),
            13f,
            secondary = true,
        ),
            lp(ctx, 6f))
        if (!memo.isNullOrEmpty()) content.addView(FrostUi.caption(ctx, "Memo: $memo"), lp(ctx, 4f))

        val list = FrostUi.card(ctx)
        steps.forEachIndexed { i, s -> list.addView(stepRow(ctx, s, last = i == steps.lastIndex)) }
        content.addView(list, lp(ctx, 20f))

        if (txidHex != null) {
            val tx = FrostUi.card(ctx, FrostUi.CardStyle.MUTED)
            tx.addView(FrostUi.caption(ctx, "Transaction id"))
            val h = txidHex.lowercase()
            val short = FrostFormat.groupHex(h.take(12)).lowercase() + " \u2026 " + FrostFormat.groupHex(h.takeLast(8)).lowercase()
            tx.addView(FrostUi.monoText(ctx, short), lp(ctx, 2f))
            if (onCopyTxid != null) {
                tx.isClickable = true
                tx.contentDescription = "Copy transaction id"
                tx.setOnClickListener { onCopyTxid(txidHex) }
            }
            content.addView(tx, lp(ctx, 12f))
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = FrostUi.dp(ctx, 16f)
            setPadding(p, FrostUi.dp(ctx, 8f), p, FrostUi.dp(ctx, 16f))
            if (note != null) addView(FrostUi.caption(ctx, note).apply { setPadding(0, 0, 0, FrostUi.dp(ctx, 10f)) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (primary != null) addView(FrostUi.primaryButton(ctx, primary.label) { primary.onClick() },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (secondary != null) addView(FrostUi.textButton(ctx, secondary.label) { secondary.onClick() },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return root
    }

    private fun stepRow(ctx: Context, s: ProgressStep, last: Boolean): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        minimumHeight = FrostUi.dp(ctx, 50f)

        // Rail: a dot and the line down to the next step.
        val rail = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, FrostUi.dp(ctx, 10f), 0, 0)
        }
        val green = FrostUi.color(ctx, R.color.fw_green)
        val red = FrostUi.color(ctx, R.color.fw_red)
        val dot = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                when (s.state) {
                    StepState.DONE -> setColor(green)
                    StepState.FAILED -> setColor(red)
                    StepState.CURRENT -> setStroke(FrostUi.dp(ctx, 1.5f), FrostUi.color(ctx, R.color.fw_text),
                        FrostUi.dp(ctx, 3f).toFloat(), FrostUi.dp(ctx, 2.5f).toFloat())
                    StepState.PENDING -> setStroke(FrostUi.dp(ctx, 1.5f), FrostUi.color(ctx, R.color.fw_s3))
                }
            }
            if (s.state == StepState.DONE) addView(ImageView(ctx).apply {
                setImageResource(R.drawable.fw_check_16)
                setColorFilter(FrostUi.color(ctx, R.color.fw_on_accent))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val p = FrostUi.dp(ctx, 4f)
                setPadding(p, p, p, p)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        rail.addView(dot, LinearLayout.LayoutParams(FrostUi.dp(ctx, 22f), FrostUi.dp(ctx, 22f)))
        if (s.state == StepState.CURRENT) turn(dot)
        val line = View(ctx).apply {
            setBackgroundColor(
                when {
                    last -> android.graphics.Color.TRANSPARENT
                    s.state == StepState.DONE -> green
                    else -> FrostUi.color(ctx, R.color.fw_s3)
                }
            )
        }
        rail.addView(line, LinearLayout.LayoutParams(FrostUi.dp(ctx, 1.5f), 0, 1f).apply { topMargin = FrostUi.dp(ctx, 2f) })
        addView(rail, LinearLayout.LayoutParams(FrostUi.dp(ctx, 22f), MATCH_PARENT))

        val text = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, FrostUi.dp(ctx, 11f), 0, FrostUi.dp(ctx, 10f))
            val active = s.state != StepState.PENDING
            addView(FrostUi.body(ctx, s.title, secondary = !active).apply {
                if (s.state == StepState.CURRENT) typeface = FrostUi.sansSemibold(ctx)
            })
            addView(FrostUi.monoText(ctx, s.detail, 12f, secondary = s.state != StepState.FAILED).apply {
                if (s.state == StepState.FAILED) setTextColor(red)
            }, lp(ctx, 2f))
        }
        addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = FrostUi.dp(ctx, 14f) })
        contentDescription = s.title + ", " + s.state.name.lowercase() + ", " + s.detail
    }

    /** Turns the dashed ring while attached; honours the system animation scale. */
    private fun turn(v: View) {
        val spin = ObjectAnimator.ofFloat(v, View.ROTATION, 0f, 360f).apply {
            duration = 2400
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
        }
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = spin.start()
            override fun onViewDetachedFromWindow(view: View) = spin.cancel()
        })
    }

    private fun lp(ctx: Context, top: Float) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = FrostUi.dp(ctx, top) }
}
