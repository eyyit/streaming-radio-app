package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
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
    private val phoneWarningColor = 0xffff8b8b.toInt()

    val CANVAS = phoneCanvasColor
    val SURFACE = phoneSurfaceColor
    val CONTROL = phoneControlColor
    val FIELD = phoneFieldColor
    val TEXT = phoneTextColor
    val MUTED = phoneMutedTextColor
    val WARNING = phoneWarningColor

    private fun phoneDensityPixels(c: Context, value: Int): Int {
        val phoneDensity = c.resources.displayMetrics.density
        return (value * phoneDensity + 0.5f).toInt()
    }

    fun dp(c: Context, value: Int) = phoneDensityPixels(c, value)

    fun shape(c: Context, color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = phoneDensityPixels(c, radius).toFloat()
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
        setTextColor(if (primary) phoneTheme.onAccent else phoneTextColor)
        includeFontPadding = false
        backgroundTintList = null
        background = shape(c, if (primary) phoneTheme.accent else phoneControlColor)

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
        background = null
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
