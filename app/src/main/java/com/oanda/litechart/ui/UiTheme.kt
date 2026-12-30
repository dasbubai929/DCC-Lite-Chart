package com.oanda.litechart.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Unified Dark Terminal — design system for DCC Lite Chart.
 *
 * Single source of truth for colors, typography, dimensions, and reusable
 * view helpers. All new UI code should reference these tokens instead of
 * hardcoded hex values.
 */
object UiTheme {

    // ═══════════════════════════════════════════════════════════════════════════
    // COLOURS
    // ═══════════════════════════════════════════════════════════════════════════

    const val SURFACE = "#0B0F17"        // Deep slate — app background
    const val SURFACE_ELEVATED = "#121926" // Cards, sheets, modals
    const val SURFACE_SUBTLE = "#1A2332"   // Subtle containers, inputs
    const val BORDER = "#222E40"           // Dividers, strokes
    const val BORDER_BRIGHT = "#344154"    // Focused / active borders

    const val ACCENT = "#D4C39E"           // Refined champagne — primary actions
    const val ACCENT_DARK = "#141A24"      // Text on accent
    const val ACCENT_MUTED = "rgba(212,195,158,0.16)" // Subtle accent fill

    const val TEXT_PRIMARY = "#F3F4F6"
    const val TEXT_SECONDARY = "#CBD5E1"
    const val TEXT_MUTED = "#8E9BB0"
    const val INVERSE_TEXT = "#141A24"

    const val BULLISH = "#34D399"
    const val BEARISH = "#F87171"
    const val NEUTRAL = "#94A3B8"

    const val STATUS_CONNECTING = "#D39B58"
    const val STATUS_LIVE = "#4F9B75"
    const val STATUS_OFFLINE = "#D65B5B"

    // ═══════════════════════════════════════════════════════════════════════════
    // DIMENSIONS (dp)
    // ═══════════════════════════════════════════════════════════════════════════

    const val RADIUS_SM = 6
    const val RADIUS_MD = 8
    const val RADIUS_LG = 12
    const val RADIUS_PILL = 20

    const val HEADER_HEIGHT = 44
    const val HEADER_BTN_SIZE = 29
    const val SHEET_HANDLE_SIZE = 38
    const val SHEET_PADDING = 16
    
    // Touch target minimum (48dp Android guideline)
    const val TOUCH_TARGET_MIN = 48
    
    // Bottom navigation
    const val BOTTOM_NAV_HEIGHT = 56
    const val BOTTOM_NAV_ICON_SIZE = 24

    // ═══════════════════════════════════════════════════════════════════════════
    // TYPOGRAPHY (sp)
    // ═══════════════════════════════════════════════════════════════════════════

    const val SIZE_CAPTION = 10f
    const val SIZE_LABEL = 11f
    const val SIZE_BODY = 12f
    const val SIZE_HEADING = 14f
    const val SIZE_SECTION = 16f

    // ═══════════════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════════════

    fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    fun sp(context: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, context.resources.displayMetrics)

    fun pill(context: Context, color: String, radiusDp: Int, strokeColor: String? = null): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(Color.parseColor(color))
            if (strokeColor != null) setStroke(dp(context, 1), Color.parseColor(strokeColor))
        }

    fun ripplePill(
        context: Context,
        color: String,
        radiusDp: Int,
        strokeColor: String? = null,
        rippleColor: String = "#33D4C39E"
    ): RippleDrawable {
        val content = pill(context, color, radiusDp, strokeColor)
        val mask = pill(context, "#FFFFFF", radiusDp)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleColor)), content, mask)
    }

    fun styleTextView(
        tv: TextView,
        size: Float = SIZE_BODY,
        color: String = TEXT_PRIMARY,
        bold: Boolean = false,
        gravity: Int = Gravity.START or Gravity.CENTER_VERTICAL
    ) {
        val ctx = tv.context
        tv.textSize = sp(ctx, size)
        tv.setTextColor(Color.parseColor(color))
        if (bold) tv.setTypeface(null, Typeface.BOLD)
        tv.gravity = gravity
    }

    fun styledIconButton(
        context: Context,
        iconRes: Int,
        bg: String = SURFACE_SUBTLE,
        stroke: String = BORDER,
        sizeDp: Int = HEADER_BTN_SIZE
    ): android.widget.ImageButton {
        return android.widget.ImageButton(context).apply {
            setImageResource(iconRes)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            background = ripplePill(context, bg, RADIUS_MD, stroke)
            minimumWidth = dp(context, sizeDp)
            minimumHeight = dp(context, sizeDp)
            isFocusable = true
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
        }
    }

    /**
     * Creates the standard drag handle used at the top of every bottom sheet.
     */
    fun dragHandle(context: Context): View =
        View(context).apply {
            background = UiTheme.pill(context, "#3B4252", 2)
            layoutParams = LinearLayout.LayoutParams(
                dp(context, SHEET_HANDLE_SIZE),
                dp(context, 4)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(context, 10)
            }
        }

    /**
     * Creates a standard sheet title + optional subtitle block.
     */
    fun sheetHeader(
        context: Context,
        title: String,
        subtitle: String? = null,
        titleColor: String = ACCENT
    ): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(context, 8) }
        }
        val labelTv = TextView(context).apply {
            text = title
            textSize = sp(context, SIZE_HEADING)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(titleColor))
        }
        UiTheme.styleTextView(labelTv, SIZE_HEADING, titleColor, true)
        col.addView(labelTv)

        if (subtitle != null) {
            val subtitleTv = TextView(context).apply {
                text = subtitle
                textSize = sp(context, SIZE_CAPTION)
                setTextColor(Color.parseColor(TEXT_MUTED))
                setPadding(0, dp(context, 2), 0, 0)
            }
            UiTheme.styleTextView(subtitleTv, SIZE_CAPTION, TEXT_MUTED, false)
            col.addView(subtitleTv)
        }
        return col
    }

    /**
     * Compute safe bottom inset for navigation bar / gesture area.
     * Approximate: on devices with gesture navigation, reserve ~28dp at bottom.
     */
    fun safeBottomInset(context: Context): Int = dp(context, 28)
}

/**
 * Add press scale-down animation feedback to any View.
 * Provides tactile micro-interaction on touch.
 */
fun View.addPressFeedback() {
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                v.animate().scaleX(0.92f).scaleY(0.92f)
                    .setDuration(150L)
                    .start()
                v.isPressed = true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                v.animate().scaleX(1f).scaleY(1f)
                    .setDuration(150L)
                    .start()
                v.isPressed = false
            }
        }
        false
    }
}
