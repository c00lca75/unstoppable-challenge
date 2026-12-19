package io.frostun.wallet.ui

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import io.frostun.wallet.R

/**
 * View builders for the Frost Wallet design (docs/design/DESIGN_SYSTEM.md).
 *
 * The app builds its screens in code, so the design lives here as small
 * factories instead of XML layouts: pill buttons, cards, mono amounts,
 * addresses with strong ends, step and PIN dots. Every builder uses the
 * fw_* colours, dimens and drawables from res/.
 */
object FrostUi {

    fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun color(ctx: Context, id: Int): Int = ContextCompat.getColor(ctx, id)

    /** Geist; falls back to the system sans if the font cannot load. */
    fun sans(ctx: Context): Typeface = ResourcesCompat.getFont(ctx, R.font.geist) ?: Typeface.SANS_SERIF

    fun sansSemibold(ctx: Context): Typeface =
        ResourcesCompat.getFont(ctx, R.font.geist_semibold) ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    /** Geist Mono for every amount, address, hash, fingerprint and the PIN pad. */
    fun mono(ctx: Context): Typeface = ResourcesCompat.getFont(ctx, R.font.geist_mono) ?: Typeface.MONOSPACE

    // ---- text -------------------------------------------------------------

    fun title(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        typeface = sansSemibold(ctx)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        letterSpacing = -0.02f
        setTextColor(color(ctx, R.color.fw_text))
    }

    fun body(ctx: Context, text: CharSequence, secondary: Boolean = false): TextView = TextView(ctx).apply {
        this.text = text
        typeface = sans(ctx)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setLineSpacing(0f, 1.3f)
        setTextColor(color(ctx, if (secondary) R.color.fw_text2 else R.color.fw_text))
    }

    fun caption(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        typeface = sans(ctx)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(color(ctx, R.color.fw_text2))
    }

    fun monoText(ctx: Context, text: CharSequence, sizeSp: Float = 13f, secondary: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            typeface = mono(ctx)
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color(ctx, if (secondary) R.color.fw_text2 else R.color.fw_text))
        }

    /** Big balance or payment amount: `12.4800 ZEC`, exact, never rounded. */
    fun amount(ctx: Context, zat: Long, unit: String = "ZEC", sizeSp: Float = 40f): TextView =
        monoText(ctx, FrostFormat.zec(zat) + " " + unit, sizeSp).apply { letterSpacing = -0.04f }

    /**
     * The whole address in mono, the first [head] and last [tail] characters
     * strong, the middle in the secondary colour. Used on Receive and in the
     * signer's review, where people compare the ends.
     */
    fun addressSpan(ctx: Context, address: String, head: Int = 6, tail: Int = 6): CharSequence {
        val (h, m, t) = FrostFormat.addressParts(address, head, tail)
        val strong = color(ctx, R.color.fw_text)
        val weak = color(ctx, R.color.fw_text2)
        val sb = SpannableStringBuilder()
        fun add(s: String, c: Int, bold: Boolean) {
            if (s.isEmpty()) return
            val start = sb.length
            sb.append(s)
            sb.setSpan(ForegroundColorSpan(c), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // Lines may break only between groups of the middle, never inside the
        // strong ends: the six characters people compare stay on one line.
        add(h, strong, true)
        if (m.isNotEmpty()) add(FrostFormat.BREAK + FrostFormat.breakable(m) + FrostFormat.BREAK, weak, false)
        add(t, strong, true)
        return sb
    }

    /**
     * Whole address, strong ends. Not selectable: the drawn text carries
     * zero-width break points, so copying must go through an explicit Copy
     * action that uses the original string. TalkBack gets the plain address.
     */
    fun addressText(ctx: Context, address: String, head: Int = 6, tail: Int = 6): TextView =
        monoText(ctx, addressSpan(ctx, address, head, tail)).apply {
            setLineSpacing(0f, 1.45f)
            setTextIsSelectable(false)
            contentDescription = address.trim()
        }

    // ---- buttons ----------------------------------------------------------

    private fun pill(ctx: Context, text: CharSequence, bg: Int, fg: Int, heightDp: Float, onClick: (View) -> Unit) =
        TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER
            typeface = sansSemibold(ctx)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (heightDp >= 52f) 16f else 14f)
            setTextColor(color(ctx, fg))
            setBackgroundResource(bg)
            minHeight = dp(ctx, heightDp)
            setPadding(dp(ctx, 20f), 0, dp(ctx, 20f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }

    /** Inverted pill: light on dark. One per screen, for the main action. */
    fun primaryButton(ctx: Context, text: CharSequence, onClick: (View) -> Unit): TextView =
        pill(ctx, text, R.drawable.fw_btn_primary, R.color.fw_on_accent, 52f, onClick)

    fun secondaryButton(ctx: Context, text: CharSequence, onClick: (View) -> Unit): TextView =
        pill(ctx, text, R.drawable.fw_btn_secondary, R.color.fw_text, 52f, onClick)

    /** 38dp pill for rows and banners ("Review", "Add"). */
    fun smallButton(ctx: Context, text: CharSequence, onClick: (View) -> Unit): TextView =
        pill(ctx, text, R.drawable.fw_btn_primary, R.color.fw_on_accent, 38f, onClick)

    /** A quiet text action under the primary button ("Back up later"). */
    fun textButton(ctx: Context, text: CharSequence, onClick: (View) -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        gravity = Gravity.CENTER
        typeface = sans(ctx)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(color(ctx, R.color.fw_text2))
        minHeight = dp(ctx, 44f)
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
    }

    // ---- containers -------------------------------------------------------

    enum class CardStyle { PLAIN, MUTED, WARNING, DANGER }

    fun card(ctx: Context, style: CardStyle = CardStyle.PLAIN): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(
            when (style) {
                CardStyle.PLAIN -> R.drawable.fw_card
                CardStyle.MUTED -> R.drawable.fw_card_muted
                CardStyle.WARNING -> R.drawable.fw_card_warning
                CardStyle.DANGER -> R.drawable.fw_card_danger
            }
        )
        val p = dp(ctx, 14f)
        setPadding(p, dp(ctx, 12f), p, dp(ctx, 12f))
    }

    /** Label on the left, mono value on the right: one line of the review card. */
    fun detailRow(ctx: Context, label: CharSequence, value: CharSequence, valueColor: Int = R.color.fw_text): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 34f)
            addView(caption(ctx, label), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(monoText(ctx, value).apply {
                gravity = Gravity.END
                setTextColor(color(ctx, valueColor))
            })
        }

    fun chip(ctx: Context, text: CharSequence, outline: Boolean = false, mono: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            typeface = if (mono) mono(ctx) else sans(ctx)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) 11f else 13f)
            setTextColor(color(ctx, R.color.fw_text2))
            setBackgroundResource(if (outline) R.drawable.fw_chip_outline else R.drawable.fw_chip)
            setPadding(dp(ctx, 10f), dp(ctx, 5f), dp(ctx, 10f), dp(ctx, 5f))
        }

    /** Onboarding progress: the current step is a short pill, the others dots. */
    fun stepDots(ctx: Context, total: Int, current: Int): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = "Step ${current + 1} of $total"
        for (i in 0 until total) {
            val v = View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(ctx, 3f).toFloat()
                    setColor(color(ctx, if (i <= current) R.color.fw_text else R.color.fw_s3))
                }
            }
            addView(v, LinearLayout.LayoutParams(dp(ctx, if (i == current) 18f else 6f), dp(ctx, 6f)).apply {
                if (i > 0) marginStart = dp(ctx, 5f)
            })
        }
    }

    /** Hollow/filled PIN dots. Call again with a new [filled] count to redraw. */
    fun pinDots(ctx: Context, filled: Int, total: Int = 6): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        contentDescription = "$filled of $total digits entered"
        for (i in 0 until total) {
            val v = View(ctx).apply {
                setBackgroundResource(if (i < filled) R.drawable.fw_pin_dot_filled else R.drawable.fw_pin_dot_empty)
            }
            addView(v, LinearLayout.LayoutParams(dp(ctx, 14f), dp(ctx, 14f)).apply {
                if (i > 0) marginStart = dp(ctx, 16f)
            })
        }
    }
}
