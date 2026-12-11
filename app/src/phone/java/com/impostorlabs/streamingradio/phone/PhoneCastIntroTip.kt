package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.mediarouter.app.MediaRouteButton
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.StationCatalog

/** Introduces speaker playback beside the existing Cast control on first use. */
internal class PhoneCastIntroTip(
    private val activity: AppCompatActivity,
    private val anchor: MediaRouteButton
) {
    private val preferences = activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private var available = false
    private var popup: PopupWindow? = null
    private var previousForeground: Drawable? = null
    private var anchorHighlighted = false
    private var layoutListener: View.OnLayoutChangeListener? = null
    private var programmaticDismiss = false

    fun setAvailable(value: Boolean) {
        available = value
        if (value) showIfAvailable() else dismiss()
    }

    fun dismiss() {
        removeLayoutListener()
        val active = popup ?: return
        programmaticDismiss = true
        try {
            active.dismiss()
        } finally {
            programmaticDismiss = false
        }
    }

    private fun acknowledge() {
        preferences.edit().putBoolean(SHOWN, true).apply()
        dismiss()
    }

    fun showIfAvailable() {
        if (!available || popup != null || activity.isFinishing ||
            preferences.getBoolean(SHOWN, false) ||
            !PhoneHelpWalkthrough.isCompleted(activity) ||
            StationCatalog.get(activity.applicationContext).all().isEmpty()) return
        if (!anchor.isAttachedToWindow || !anchor.isLaidOut || !anchor.isShown ||
            !anchor.isEnabled || anchor.width == 0 || anchor.height == 0) {
            waitForVisibleAnchor()
            return
        }

        runCatching { show() }.onFailure { displayFailure ->
            Log.w(INTRO_TIP_LOG_CATEGORY, "Could not show the Cast introduction", displayFailure)
            popup?.dismiss()
            popup = null
            restoreAnchor()
        }
    }

    private fun show() {
        val tipTheme = AppearanceTheme.current(activity)
        val hostView = anchor.rootView
        val edgeInset = tipPixels(16)
        val tipWidth = (hostView.width - 2 * edgeInset).coerceAtMost(tipPixels(288))
        if (tipWidth <= 0) return
        val tipContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(tipPixels(16), tipPixels(14), tipPixels(16), tipPixels(8))
            background = PhoneUi.shape(activity, tipTheme.accent, 14)
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ViewCompat.setAccessibilityPaneTitle(this, "Cast introduction")
        }
        tipContent.addView(TextView(activity).apply {
            text = "Play on a speaker"
            textSize = 16f
            setTextColor(tipTheme.onAccent)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
        })
        tipContent.addView(TextView(activity).apply {
            text = "Tap the Cast button to choose an available speaker."
            textSize = 14f
            setTextColor(tipTheme.onAccent)
            includeFontPadding = false
            setPadding(0, tipPixels(6), 0, tipPixels(4))
        })
        val acknowledgeTip = TextView(activity).apply {
            text = "Got it"
            textSize = 14f
            setTextColor(tipTheme.onAccent)
            gravity = Gravity.CENTER
            minHeight = tipPixels(48)
            minWidth = tipPixels(64)
            isFocusable = true
            isClickable = true
            background = PhoneUi.rippleSurface(activity, tipTheme.accent, radius = 12, darkRipple = true)
            PhoneUi.exposeButtonRole(this)
            contentDescription = "Dismiss Cast introduction"
            setPadding(tipPixels(12), tipPixels(8), tipPixels(12), tipPixels(8))
            setOnClickListener { this@PhoneCastIntroTip.acknowledge() }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN) {
                    this@PhoneCastIntroTip.acknowledge()
                    true
                } else false
            }
        }
        tipContent.addView(acknowledgeTip, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.END
        })

        tipContent.measure(
            View.MeasureSpec.makeMeasureSpec(tipWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val tipHeight = tipContent.measuredHeight
        val dismissOnBack = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = acknowledge()
        }
        val tipWindow = PopupWindow(
            tipContent,
            tipWidth,
            tipHeight,
            Build.VERSION.SDK_INT >= 29
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = tipPixels(8).toFloat()
            isOutsideTouchable = true
            if (Build.VERSION.SDK_INT >= 29) isTouchModal = false
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            setOnDismissListener {
                if (!programmaticDismiss) {
                    preferences.edit().putBoolean(SHOWN, true).apply()
                }
                dismissOnBack.remove()
                restoreAnchor()
                popup = null
            }
        }
        val castPosition = IntArray(2).also(anchor::getLocationInWindow)
        val hostPosition = IntArray(2).also(hostView::getLocationInWindow)
        val castTop = castPosition[1] - hostPosition[1]
        val belowCast = castTop + anchor.height + tipPixels(8)
        val tipTop = if (belowCast + tipHeight <= hostView.height - edgeInset) {
            belowCast
        } else {
            (castTop - tipHeight - tipPixels(8)).coerceAtLeast(edgeInset)
        }
        val tipLeft = (castPosition[0] - hostPosition[0] + anchor.width - tipWidth)
            .coerceIn(edgeInset, hostView.width - tipWidth - edgeInset)
        val tipStart = if (hostView.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            hostView.width - tipWidth - tipLeft
        } else {
            tipLeft
        }

        previousForeground = anchor.foreground
        anchorHighlighted = true
        anchor.foreground = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(tipPixels(2), tipTheme.accent)
        }
        popup = tipWindow
        tipWindow.showAtLocation(hostView, Gravity.TOP or Gravity.START, tipStart, tipTop)
        activity.onBackPressedDispatcher.addCallback(activity, dismissOnBack)
        removeLayoutListener()
        acknowledgeTip.requestFocus()
        tipContent.announceForAccessibility(
            "Play on a speaker. Tap the Cast button to choose an available speaker."
        )
    }

    private fun restoreAnchor() {
        if (anchorHighlighted) anchor.foreground = previousForeground
        anchorHighlighted = false
        previousForeground = null
    }

    private fun waitForVisibleAnchor() {
        if (layoutListener != null || !anchor.isAttachedToWindow) return
        val visibilityListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            showIfAvailable()
        }
        layoutListener = visibilityListener
        anchor.addOnLayoutChangeListener(visibilityListener)
        anchor.post { showIfAvailable() }
    }

    private fun removeLayoutListener() {
        layoutListener?.let(anchor::removeOnLayoutChangeListener)
        layoutListener = null
    }

    private fun tipPixels(value: Int): Int = PhoneUi.dp(activity, value)

    private companion object {
        const val INTRO_TIP_LOG_CATEGORY = "PhoneCastIntroTip"
        const val PREFERENCES = "phone_cast_intro_tip"
        const val SHOWN = "shown"
    }
}
