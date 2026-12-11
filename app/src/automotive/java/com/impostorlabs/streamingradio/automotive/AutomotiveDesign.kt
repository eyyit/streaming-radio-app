package com.impostorlabs.streamingradio.automotive

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import com.impostorlabs.streamingradio.data.AppearanceTheme

/** Approved neutral UI chrome. Artwork, warnings and selected accents keep their colors. */
internal object AutomotiveDesign {
    const val BUTTON_TEXT_SP = 18f
    const val SETTINGS_LABEL_SP = 22f
    const val SETTINGS_FONT_FAMILY = "sans-serif"
    const val SETTINGS_ROW_HEIGHT_DP = 56
    const val SETTINGS_SWITCH_HEIGHT_DP = 48
    const val LARGE_MANAGEMENT_LABEL_SP = 36f
    const val LARGE_MANAGEMENT_ROW_HEIGHT_DP = 112
    const val LARGE_MANAGEMENT_HEADER_HEIGHT_DP = 80
    const val LARGE_MANAGEMENT_ACTION_SP = 28f
    const val LARGE_MANAGEMENT_ACTION_HEIGHT_DP = 72
    const val CANVAS = 0xff0d0e12.toInt()
    const val SURFACE = 0xff20252c.toInt()
    const val CONTROL = 0xff333a43.toInt()
    const val FIELD = 0xff15191e.toInt()
    const val MUTED = 0xffbdc6d0.toInt()
    const val TEXT = 0xfff4f5f7.toInt()
    const val BORDER = 0xff778390.toInt()
    const val STATUS_DIM = 0xff89939d.toInt()
    const val SUCCESS = 0xff83d9a3.toInt()
    const val ERROR = 0xffff8b8b.toInt()
    const val DANGER = 0xffd93848.toInt()
    const val DIVIDER = 0x66778390
    const val RIPPLE_LIGHT = 0x33ffffff
    const val RIPPLE_DARK = 0x3307151d

    val BADGE_PALETTE = intArrayOf(
        0xFF3E667A.toInt(),
        0xFF8A5830.toInt(),
        0xFF4F6F6E.toInt(),
        0xFF3E694C.toInt(),
        0xFF6B5374.toInt(),
        0xFF7A4B56.toInt()
    )

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun rippleSurface(
        context: Context,
        color: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 2,
        darkRipple: Boolean = false
    ): Drawable {
        val radiusPx = dp(context, radiusDp).toFloat()
        val disabledColor = (color and 0x00ffffff) or 0x6e000000
        val fillStates = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(disabledColor, color)
        )
        val strokeStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(TEXT, strokeColor ?: Color.TRANSPARENT)
        )
        val strokePx = dp(context, if (strokeColor != null) strokeWidthDp else 3).coerceAtLeast(2)
        val surface = GradientDrawable().apply {
            this.color = fillStates
            cornerRadius = radiusPx
            setStroke(strokePx, strokeStates)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        return RippleDrawable(
            ColorStateList.valueOf(if (darkRipple) RIPPLE_DARK else RIPPLE_LIGHT),
            surface,
            mask
        )
    }

    fun iconRipple(context: Context, radiusDp: Int = 24): Drawable {
        val radiusPx = dp(context, radiusDp).toFloat()
        val focused = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radiusPx
            setStroke(dp(context, 3).coerceAtLeast(2), TEXT)
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(RIPPLE_LIGHT), states, mask)
    }

    fun fieldBackground(
        context: Context,
        accentColor: Int = AppearanceTheme.current(context).accent,
        radiusDp: Int = 12
    ): Drawable {
        val radiusPx = dp(context, radiusDp).toFloat()
        val focused = GradientDrawable().apply {
            setColor(FIELD)
            cornerRadius = radiusPx
            setStroke(dp(context, 2).coerceAtLeast(2), accentColor)
        }
        val normal = GradientDrawable().apply {
            setColor(FIELD)
            cornerRadius = radiusPx
            setStroke(dp(context, 2).coerceAtLeast(1), BORDER)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun exposeButtonRole(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }
}

