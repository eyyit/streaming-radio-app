package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.impostorlabs.streamingradio.data.AppearanceTheme

internal object PhoneUi {
    private val phoneCanvasColor = 0xff0d0e12.toInt()
    private val phoneSurfaceColor = 0xff20252c.toInt()
    private val phoneControlColor = 0xff333a43.toInt()
    private val phoneFieldColor = 0xff15191e.toInt()
    private val phoneTextColor = 0xfff4f5f7.toInt()
    private val phoneMutedTextColor = 0xffbdc6d0.toInt()
    private val phoneBorderColor = 0xff778390.toInt()
    private val phoneWarningColor = 0xffff8b8b.toInt()
    private val phoneDangerSurfaceColor = 0xffd93848.toInt()
    private val phoneRippleLightColor = 0x33ffffff
    private val phoneRippleDarkColor = 0x3307151d
    const val MAX_CONTENT_WIDTH_DP = 640

    val CANVAS = phoneCanvasColor
    val SURFACE = phoneSurfaceColor
    val CONTROL = phoneControlColor
    val FIELD = phoneFieldColor
    val TEXT = phoneTextColor
    val MUTED = phoneMutedTextColor
    val BORDER = phoneBorderColor
    val WARNING = phoneWarningColor
    val DANGER = phoneDangerSurfaceColor

    private fun phoneDensityPixels(c: Context, value: Int): Int {
        val phoneDensity = c.resources.displayMetrics.density
        return (value * phoneDensity + 0.5f).toInt()
    }

    fun dp(c: Context, value: Int) = phoneDensityPixels(c, value)

    fun shape(c: Context, color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = phoneDensityPixels(c, radius).toFloat()
    }

    fun rippleSurface(
        c: Context,
        color: Int,
        radius: Int = 12,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1,
        darkRipple: Boolean = false
    ): Drawable {
        val radiusPx = phoneDensityPixels(c, radius).toFloat()
        val normal = GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
            if (strokeColor != null) setStroke(phoneDensityPixels(c, strokeWidthDp), strokeColor)
        }
        val focused = GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
            setStroke(phoneDensityPixels(c, 2), phoneTextColor)
        }
        val disabled = GradientDrawable().apply {
            setColor(color)
            alpha = 110
            cornerRadius = radiusPx
            if (strokeColor != null) setStroke(phoneDensityPixels(c, strokeWidthDp), strokeColor)
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), disabled)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        val rippleColor = if (darkRipple) phoneRippleDarkColor else phoneRippleLightColor
        return RippleDrawable(ColorStateList.valueOf(rippleColor), states, mask)
    }

    fun iconRipple(c: Context, radius: Int = 24): Drawable {
        val radiusPx = phoneDensityPixels(c, radius).toFloat()
        val focused = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radiusPx
            setStroke(phoneDensityPixels(c, 2), phoneTextColor)
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(phoneRippleLightColor), states, mask)
    }

    fun fieldBackground(c: Context, accentColor: Int = AppearanceTheme.current(c).accent, radius: Int = 12): Drawable {
        val radiusPx = phoneDensityPixels(c, radius).toFloat()
        val focused = GradientDrawable().apply {
            setColor(phoneFieldColor)
            cornerRadius = radiusPx
            setStroke(phoneDensityPixels(c, 2), accentColor)
        }
        val normal = GradientDrawable().apply {
            setColor(phoneFieldColor)
            cornerRadius = radiusPx
            setStroke(phoneDensityPixels(c, 1), phoneBorderColor)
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

    fun applyTabularNumbers(view: TextView) {
        view.fontFeatureSettings = "tnum"
    }

    fun centeredContentParams(c: Context): LinearLayout.LayoutParams {
        val screenWidthDp = c.resources.configuration.screenWidthDp
        val width = if (screenWidthDp > MAX_CONTENT_WIDTH_DP) dp(c, MAX_CONTENT_WIDTH_DP) else LinearLayout.LayoutParams.MATCH_PARENT
        return LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
    }

    fun column(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
    }

    fun row(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun text(
        c: Context,
        value: String = "",
        size: Float = 16f,
        muted: Boolean = false
    ) = TextView(c).apply {
        text = value
        textSize = size
        setTextColor(if (muted) phoneMutedTextColor else phoneTextColor)
        includeFontPadding = false
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    fun heading(c: Context, value: String) = text(c, value, 24f).apply {
        setTypeface(typeface, Typeface.BOLD)
        ViewCompat.setAccessibilityHeading(this, true)
    }

    fun button(
        c: Context,
        value: String,
        primary: Boolean = false,
        action: () -> Unit
    ) = Button(c).apply {
        text = value
        textSize = 16f
        isAllCaps = false

        val controlHeight = phoneDensityPixels(c, 48)
        minHeight = controlHeight
        minimumHeight = controlHeight

        val phoneTheme = AppearanceTheme.current(c)
        val enabledText = if (primary) phoneTheme.onAccent else phoneTextColor
        val disabledText = (enabledText and 0x00ffffff) or 0x73000000
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledText, enabledText)
            )
        )
        includeFontPadding = false
        backgroundTintList = null
        background = rippleSurface(
            c,
            if (primary) phoneTheme.accent else phoneControlColor,
            radius = 12,
            darkRipple = primary
        )

        val horizontalInset = phoneDensityPixels(c, 12)
        val verticalInset = phoneDensityPixels(c, 8)
        setPadding(horizontalInset, verticalInset, horizontalInset, verticalInset)
        setOnClickListener { action() }
    }

    fun icon(
        c: Context,
        drawable: Int,
        name: String,
        size: Int = 48
    ) = ImageButton(c).apply {
        val targetEdge = phoneDensityPixels(c, size)
        layoutParams = LinearLayout.LayoutParams(targetEdge, targetEdge)
        setImageResource(drawable)
        imageTintList = ColorStateList.valueOf(phoneTextColor)
        background = iconRipple(c, radius = size / 2)
        contentDescription = name

        val glyphInset = phoneDensityPixels(c, 12)
        setPadding(glyphInset, glyphInset, glyphInset, glyphInset)
    }

    fun divider(c: Context) = View(c).apply {
        setBackgroundColor(phoneControlColor)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            phoneDensityPixels(c, 1)
        )
    }

    fun gap(c: Context, height: Int) = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(1, phoneDensityPixels(c, height))
    }
}
