package com.limelight.xr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** Colors and widgets shared by the control bar, options menu and move handle. */
object XrUi {
    val BACKGROUND = Color.argb(240, 18, 20, 26)
    val CARD = Color.rgb(32, 35, 44)
    val CHIP = Color.rgb(48, 52, 64)
    val ACCENT = Color.rgb(96, 156, 255)
    val DANGER = Color.rgb(222, 82, 82)
    val TEXT = Color.rgb(238, 240, 246)
    val MUTED = Color.rgb(150, 157, 172)

    fun rounded(color: Int, radius: Float, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        strokeColor?.let { setStroke(2, it) }
    }

    /** Rounded background that lightens while pressed. */
    fun pressable(color: Int, radius: Float, strokeColor: Int? = null) = RippleDrawable(
        ColorStateList.valueOf(Color.argb(70, 255, 255, 255)),
        rounded(color, radius, strokeColor),
        rounded(Color.WHITE, radius),
    )

    fun text(context: Context, value: String, size: Float, color: Int = TEXT, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun chip(
        context: Context,
        label: String,
        color: Int = CHIP,
        textColor: Int = TEXT,
        size: Float = 17f,
        radius: Float = 999f,
        onClick: (TextView) -> Unit,
    ) = TextView(context).apply {
        text = label
        textSize = size
        setTextColor(textColor)
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(30, 16, 30, 16)
        background = pressable(color, radius)
        isClickable = true
        setOnClickListener { onClick(this) }
    }

    fun spacer(context: Context, width: Int = 12, height: Int = 12) =
        View(context).apply { layoutParams = LinearLayout.LayoutParams(width, height) }
}

/** Builds a column of option rows: sections, button rows, choices and steppers. */
class MenuColumn(private val context: Context) {
    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    fun section(title: String) {
        view.addView(XrUi.text(context, title.uppercase(), 13f, XrUi.ACCENT, bold = true).apply {
            letterSpacing = 0.12f
            setPadding(8, if (view.childCount == 0) 0 else 28, 0, 10)
        })
    }

    private fun row(label: String, hint: String?, content: View) {
        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(XrUi.text(context, label, 17f))
            hint?.let { addView(XrUi.text(context, it, 13f, XrUi.MUTED)) }
        }
        view.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = XrUi.rounded(XrUi.CARD, 22f)
            setPadding(24, 14, 14, 14)
            addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(content)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = 10 })
    }

    /** Segmented control; the selected option is highlighted. */
    fun choice(label: String, options: List<String>, selected: Int, hint: String? = null, onPick: (Int) -> Unit) {
        val group = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = XrUi.rounded(XrUi.CHIP, 999f)
            setPadding(4, 4, 4, 4)
            options.forEachIndexed { i, option ->
                val on = i == selected
                addView(XrUi.chip(
                    context, option,
                    color = if (on) XrUi.ACCENT else XrUi.CHIP,
                    textColor = if (on) Color.WHITE else XrUi.MUTED,
                    size = 15f,
                ) { onPick(i) })
            }
        }
        row(label, hint, group)
    }

    fun stepper(label: String, value: String, hint: String? = null, onStep: (Int) -> Unit) {
        val group = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(XrUi.chip(context, "−", size = 20f) { onStep(-1) })
            addView(XrUi.text(context, value, 16f).apply {
                gravity = Gravity.CENTER
                minWidth = 130
            })
            addView(XrUi.chip(context, "+", size = 20f) { onStep(1) })
        }
        row(label, hint, group)
    }

    fun action(label: String, hint: String? = null, button: String, color: Int = XrUi.CHIP, onClick: () -> Unit) {
        row(label, hint, XrUi.chip(context, button, color = color, size = 15f) { onClick() })
    }

    /** A row of buttons that wraps onto more rows when they don't fit. */
    fun buttons(items: List<Pair<String, () -> Unit>>, perRow: Int = 3) {
        items.chunked(perRow).forEach { chunk ->
            view.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                chunk.forEachIndexed { i, (label, onClick) ->
                    addView(
                        XrUi.chip(context, label, size = 15f) { onClick() }.apply {
                            background = XrUi.pressable(XrUi.CARD, 22f)
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { if (i > 0) leftMargin = 10 },
                    )
                }
                repeat(perRow - chunk.size) {
                    addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = 10 })
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = 10 })
        }
    }

    fun note(text: String) {
        view.addView(XrUi.text(context, text, 14f, XrUi.MUTED).apply {
            setLineSpacing(0f, 1.25f)
            background = XrUi.rounded(XrUi.CARD, 22f)
            setPadding(24, 18, 24, 18)
        })
    }
}
