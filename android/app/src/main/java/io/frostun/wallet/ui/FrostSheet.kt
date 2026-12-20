package io.frostun.wallet.ui

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.frostun.wallet.R

/**
 * The design's bottom sheet, with the builder calls of AlertDialog.Builder so a
 * dialog moves over by changing its constructor: a handle, the title, the
 * message, an optional view or list, and pill buttons stacked full width.
 *
 * Order of the buttons, top to bottom: positive (the inverted primary, or red
 * when [setDestructiveButton] set it), neutral, negative (both secondary).
 * Every button dismisses the sheet before its listener runs.
 */
class FrostSheet(private val ctx: Context) {
    private class Button(
        val label: CharSequence,
        val listener: ((DialogInterface, Int) -> Unit)?,
        val destructive: Boolean = false,
    )

    private var title: CharSequence? = null
    private var message: CharSequence? = null
    private var view: View? = null
    private var items: Array<out CharSequence>? = null
    private var itemsListener: ((DialogInterface, Int) -> Unit)? = null
    private var positive: Button? = null
    private var neutral: Button? = null
    private var negative: Button? = null
    private var cancelable = true

    fun setTitle(text: CharSequence) = apply { title = text }
    fun setMessage(text: CharSequence) = apply { message = text }
    fun setView(v: View) = apply { view = v }
    fun setCancelable(value: Boolean) = apply { cancelable = value }

    fun setItems(labels: Array<out CharSequence>, listener: ((DialogInterface, Int) -> Unit)?) = apply {
        items = labels
        itemsListener = listener
    }

    fun setPositiveButton(label: CharSequence, listener: ((DialogInterface, Int) -> Unit)?) = apply {
        positive = Button(label, listener)
    }

    /** The positive button drawn red: for deleting, replacing, or running an unsafe path. */
    fun setDestructiveButton(label: CharSequence, listener: ((DialogInterface, Int) -> Unit)?) = apply {
        positive = Button(label, listener, destructive = true)
    }

    fun setNeutralButton(label: CharSequence, listener: ((DialogInterface, Int) -> Unit)?) = apply {
        neutral = Button(label, listener)
    }

    fun setNegativeButton(label: CharSequence, listener: ((DialogInterface, Int) -> Unit)?) = apply {
        negative = Button(label, listener)
    }

    fun show(): Dialog {
        val dialog = BottomSheetDialog(ctx)
        val dp = { v: Float -> FrostUi.dp(ctx, v) }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(10f), dp(24f), dp(24f))
        }
        // Handle
        content.addView(View(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2f).toFloat()
                setColor(FrostUi.color(ctx, R.color.fw_s3))
            }
        }, LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(18f)
        })
        title?.let {
            content.addView(TextView(ctx).apply {
                text = it
                typeface = FrostUi.sansSemibold(ctx)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                letterSpacing = -0.01f
                setTextColor(FrostUi.color(ctx, R.color.fw_text))
            })
        }
        message?.let {
            content.addView(FrostUi.body(ctx, it, secondary = true).apply {
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8f) })
        }
        view?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            content.addView(it, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16f) })
        }
        items?.let { labels ->
            val list = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.fw_card)
                clipToOutline = true
            }
            labels.forEachIndexed { i, label ->
                if (i > 0) {
                    list.addView(View(ctx).apply { setBackgroundColor(FrostUi.color(ctx, R.color.fw_s3)) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
                }
                list.addView(TextView(ctx).apply {
                    text = label
                    typeface = FrostUi.sans(ctx)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(FrostUi.color(ctx, R.color.fw_text))
                    minHeight = dp(52f)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16f), 0, dp(16f), 0)
                    val ripple = TypedValue()
                    ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                    foreground = ctx.getDrawable(ripple.resourceId)
                    setOnClickListener {
                        dialog.dismiss()
                        itemsListener?.invoke(dialog, i)
                    }
                })
            }
            content.addView(list, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16f) })
        }
        var first = true
        listOf(
            positive to DialogInterface.BUTTON_POSITIVE,
            neutral to DialogInterface.BUTTON_NEUTRAL,
            negative to DialogInterface.BUTTON_NEGATIVE,
        ).forEach { (button, which) ->
            if (button == null) return@forEach
            val onClick: (View) -> Unit = {
                dialog.dismiss()
                button.listener?.invoke(dialog, which)
            }
            val pill = when {
                which != DialogInterface.BUTTON_POSITIVE -> FrostUi.secondaryButton(ctx, button.label, onClick)
                button.destructive -> FrostUi.primaryButton(ctx, button.label, onClick).apply {
                    setBackgroundResource(R.drawable.fw_btn_danger)
                }
                else -> FrostUi.primaryButton(ctx, button.label, onClick)
            }
            content.addView(pill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(if (first) 24f else 10f) })
            first = false
        }
        dialog.setContentView(ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        })
        dialog.setCancelable(cancelable)
        dialog.setOnShowListener {
            dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
                sheet.setBackgroundResource(R.drawable.fw_sheet_top)
                BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        dialog.show()
        return dialog
    }
}
