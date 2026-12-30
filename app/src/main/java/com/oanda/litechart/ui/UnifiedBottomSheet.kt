package com.oanda.litechart.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.oanda.litechart.ainews.BottomSheetChromeHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ValueAnimator

/**
 * Unified bottom sheet for DCC Lite Chart.
 *
 * Every secondary sheet (watchlist, alerts, timeframe, overflow menu, AI news,
 * AI settings) uses this component so they share a consistent drag handle,
 * header, surface, corner radius, padding, and window-insets handling.
 *
 * Usage:
 *   val dialog = UnifiedBottomSheet.show(activity, "Title", "Subtitle") { content ->
 *       content.addView(myView)
 *   }
 *   dialog.show()
 */
object UnifiedBottomSheet {

    private const val BG_SHEET = UiTheme.SURFACE

    fun show(
        activity: Activity,
        title: String?,
        subtitle: String? = null,
        heightRatio: Float = 0.90f,
        dragTargets: List<View> = emptyList(),
        onDismiss: (() -> Unit)? = null,
        buildContent: (LinearLayout) -> Unit
    ): BottomSheetDialog {
        val ctx = activity
        val dialog = BottomSheetDialog(ctx)

        BottomSheetChromeHelper.configureWindow(dialog, secure = false)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG_SHEET))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Drag handle
        val handleWrap = android.widget.FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
            setPadding(0, UiTheme.dp(ctx, 7), 0, UiTheme.dp(ctx, 2))
        }
        handleWrap.addView(UiTheme.dragHandle(ctx))
        root.addView(handleWrap)

        // Header (title + optional subtitle)
        if (title != null) {
            val header = UiTheme.sheetHeader(ctx, title, subtitle)
            header.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiTheme.dp(ctx, 14)
                leftMargin = UiTheme.dp(ctx, 14)
                rightMargin = UiTheme.dp(ctx, 12)
                bottomMargin = UiTheme.dp(ctx, 8)
            }
            root.addView(header)
        }

        // Divider
        root.addView(View(ctx).apply {
            setBackgroundColor(Color.parseColor(UiTheme.BORDER))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiTheme.dp(ctx, 1)
            ).apply {
                leftMargin = UiTheme.dp(ctx, 14)
                rightMargin = UiTheme.dp(ctx, 14)
                topMargin = UiTheme.dp(ctx, 4)
                bottomMargin = UiTheme.dp(ctx, 8)
            }
        })

        // Content container
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0
            ).apply { weight = 1f }
            setPadding(
                UiTheme.dp(ctx, UiTheme.SHEET_PADDING),
                0,
                UiTheme.dp(ctx, UiTheme.SHEET_PADDING),
                UiTheme.dp(ctx, UiTheme.SHEET_PADDING)
            )
        }
        buildContent(content)
        root.addView(content)

        dialog.setContentView(root)

        // Attach bottom sheet behavior + insets
        val allDragTargets = mutableListOf<View>()
        allDragTargets.add(handleWrap)
        if (title != null) allDragTargets.add(root.getChildAt(1)) // header view
        allDragTargets.addAll(dragTargets)

        BottomSheetChromeHelper.attachBehaviorAndInsets(
            activity = ctx,
            dialog = dialog,
            root = root,
            bgSheetHex = BG_SHEET,
            heightRatio = heightRatio,
            dragTargets = allDragTargets,
            onImeOpened = null
        )

        dialog.setOnDismissListener {
            if (onDismiss != null) onDismiss()
        }

        return dialog
    }

    /**
     * Adds a standard action row (button + trailing text) to a sheet content area.
     */
    fun actionRow(
        context: Context,
        label: String,
        value: String,
        onClick: (() -> Unit)? = null,
        valueColor: String = UiTheme.TEXT_SECONDARY
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiTheme.dp(context, 10) }
        }
        UiTheme.styleTextView(context, row.apply {
            text = label
            textSize = UiTheme.SIZE_LABEL
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiTheme.TEXT_MUTED)
        }, UiTheme.SIZE_LABEL, UiTheme.TEXT_MUTED, true)
        row.addView((row.getChildAt(0) as TextView))

        UiTheme.styleTextView(context, row.apply {
            text = value
            textSize = UiTheme.SIZE_BODY
            setTextColor(valueColor)
        }, UiTheme.SIZE_BODY, valueColor, false)
        row.addView((row.getChildAt(1) as TextView))

        if (onClick != null) {
            row.isClickable = true
            row.isFocusable = true
            row.background = UiTheme.ripplePill(context, UiTheme.SURFACE_SUBTLE, UiTheme.RADIUS_MD)
            row.setOnClickListener { onClick() }
        }

        return row
    }

    /**
     * Adds a standard tappable button to a sheet content area.
     */
    fun actionButton(
        context: Context,
        label: String,
        onClick: () -> Unit,
        accent: Boolean = false,
        heightDp: Int = 38
    ): android.widget.Button {
        val btn = android.widget.Button(context).apply {
            text = label
            isAllCaps = false
            textSize = UiTheme.sp(context, UiTheme.SIZE_BODY)
            setTypeface(null, if (accent) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(Color.parseColor(if (accent) UiTheme.ACCENT_DARK else UiTheme.TEXT_PRIMARY))
            background = UiTheme.ripplePill(
                context,
                if (accent) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE,
                UiTheme.RADIUS_MD,
                if (accent) UiTheme.ACCENT else UiTheme.BORDER
            )
            minimumHeight = UiTheme.dp(context, heightDp)
            minHeight = UiTheme.dp(context, heightDp)
            stateListAnimator = null
            setPadding(UiTheme.dp(context, 11), 0, UiTheme.dp(context, 11), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiTheme.dp(context, heightDp)
            )
        }
        btn.setOnClickListener { onClick() }
        return btn
    }
}
