package com.oanda.litechart.ainews

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.util.TypedValue
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Shared BottomSheetDialog chrome helper: edge-to-edge WindowInsetsCompat (IME + nav bar + cutout),
 * header-only drag-to-dismiss gesture, and optional FLAG_SECURE protection.
 */
object BottomSheetChromeHelper {

    fun configureWindow(dialog: BottomSheetDialog, secure: Boolean = false) {
        dialog.window?.let { win ->
            if (secure) win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            WindowCompat.setDecorFitsSystemWindows(win, false)
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            WindowCompat.getInsetsController(win, win.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    fun attachBehaviorAndInsets(
        activity: Activity,
        dialog: BottomSheetDialog,
        root: View,
        bgSheetHex: String,
        heightRatio: Float,
        dragTargets: List<View>,
        onImeOpened: (() -> Unit)? = null
    ) {
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()

        val container = dialog.findViewById<View>(com.google.android.material.R.id.container)
        val coordinator = dialog.findViewById<View>(com.google.android.material.R.id.coordinator)
        val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        container?.apply { fitsSystemWindows = false; setPadding(0, 0, 0, 0) }
        coordinator?.apply { fitsSystemWindows = false; setPadding(0, 0, 0, 0) }
        sheet.fitsSystemWindows = false
        sheet.setBackgroundColor(Color.parseColor(bgSheetHex))
        val behavior = BottomSheetBehavior.from(sheet).apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
            isDraggable = false
        }
        sheet.translationY = 0f

        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        for (target in dragTargets) {
            var downX = 0f
            var downY = 0f
            var startY = 0f
            var dragging = false
            var vt: VelocityTracker? = null
            target.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        (sheet.tag as? ValueAnimator)?.cancel()
                        sheet.tag = null
                        downX = event.rawX; downY = event.rawY
                        startY = sheet.translationY; dragging = false
                        vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(event) }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        vt?.addMovement(event)
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx) * 1.15f) {
                            dragging = true
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (dragging) sheet.translationY = (startY + dy).coerceAtLeast(0f)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        vt?.addMovement(event)
                        vt?.computeCurrentVelocity(1000)
                        val vy = vt?.yVelocity ?: 0f
                        vt?.recycle(); vt = null
                        if (dragging) {
                            val dismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                                (sheet.translationY >= dp(96) || vy >= dp(900))
                            val endY = if (dismiss) sheet.height.toFloat() else 0f
                            (sheet.tag as? ValueAnimator)?.cancel()
                            sheet.tag = ValueAnimator.ofFloat(sheet.translationY, endY).apply {
                                duration = if (dismiss) 190L else 230L
                                interpolator = DecelerateInterpolator(1.8f)
                                addUpdateListener { sheet.translationY = it.animatedValue as Float }
                                if (dismiss) addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                                            dialog.dismiss()
                                        }
                                    }
                                })
                                start()
                            }
                        } else if (event.actionMasked == MotionEvent.ACTION_UP && view.isClickable) {
                            view.performClick()
                        }
                        dragging = false
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> true
                }
            }
        }

        var lastImeBottom = 0
        val insetTarget = container ?: sheet
        ViewCompat.setOnApplyWindowInsetsListener(insetTarget) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val sysTop = maxOf(
                insets.getInsets(WindowInsetsCompat.Type.statusBars()).top,
                insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            )
            val screenH = activity.resources.displayMetrics.heightPixels
            val containerH = container?.height ?: 0
            val hostH = if (containerH > 0) minOf(containerH, screenH) else screenH
            val padBottom = if (imeBottom > 0) imeBottom else navBottom
            val availH = (hostH - sysTop - padBottom).coerceAtLeast(dp(220))
            val targetH = if (imeBottom > 0) availH else ((hostH - sysTop) * heightRatio).toInt().coerceAtLeast(dp(320))
            behavior.maxHeight = hostH
            val lp = root.layoutParams
            if (lp != null && lp.height != targetH) {
                lp.height = targetH
                root.layoutParams = lp
            }
            if (sheet.paddingBottom != padBottom) {
                sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, padBottom)
            }
            if (imeBottom > 0 && imeBottom != lastImeBottom) onImeOpened?.invoke()
            lastImeBottom = imeBottom
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(insetTarget)
    }
}
