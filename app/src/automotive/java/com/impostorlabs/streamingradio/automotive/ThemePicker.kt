package com.impostorlabs.streamingradio.automotive

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.PathParser
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme

/** Presents the approved accent samples without changing their geometry. */
object ThemePicker {
    private var pickerOwner: PickerSession? = null

    fun handleBack(): Boolean = close(notifyClosed = true)

    fun close(notifyClosed: Boolean = false): Boolean {
        val session = pickerOwner ?: return false
        session.dismiss(notifyClosed)
        return true
    }

    fun show(
        activity: Activity,
        changed: () -> Unit,
        closed: () -> Unit,
        host: ViewGroup? = null
    ) {
        close()
        val session = PickerSession(activity, changed, closed, host)
        pickerOwner = session
        session.present()
    }

    private class DisplayUnits(private val resources: Resources) {
        fun pixels(value: Float): Float = value * resources.displayMetrics.density

        fun layout(value: Int): Int = pixels(value.toFloat()).toInt()
    }

    /** Owns attachment, selection callbacks and the single dismissal path. */
    private class PickerSession(
        private val activity: Activity,
        private val changed: () -> Unit,
        private val closed: () -> Unit,
        private val host: ViewGroup?
    ) {
        private val units = DisplayUnits(activity.resources)
        private val pickerDialog = if (host == null) Dialog(activity) else null
        private val presetChoices = mutableListOf<ThemeRow>()
        private var hostLayer: View? = null
        private var dismissalComplete = false
        private lateinit var doneButton: TextView

        fun dismiss(notifyClosed: Boolean) {
            release(notifyClosed, dismissWindow = true)
        }

        private fun release(notifyClosed: Boolean, dismissWindow: Boolean) {
            if (dismissalComplete) return
            dismissalComplete = true
            if (pickerOwner === this) pickerOwner = null

            hostLayer?.let { host?.removeView(it) }
            hostLayer = null

            pickerDialog?.setOnDismissListener(null)
            if (dismissWindow) pickerDialog?.dismiss()
            if (notifyClosed) closed()
        }

        fun present() {
            pickerDialog?.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val pickerSurface = buildSurface()
            refreshSelection()

            val container = host
            if (container != null) {
                val overlay = FrameLayout(activity).apply {
                    setBackgroundColor(AutomotiveDesign.CANVAS)
                    addView(
                        pickerSurface,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        ).apply {
                            setMargins(
                                units.layout(22),
                                units.layout(16),
                                units.layout(22),
                                units.layout(16)
                            )
                        }
                    )
                }
                hostLayer = overlay
                container.addView(
                    overlay,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                return
            }

            pickerDialog?.apply {
                setContentView(pickerSurface)
                setCanceledOnTouchOutside(false)
                setOnDismissListener {
                    release(notifyClosed = true, dismissWindow = false)
                }
                show()
                window?.apply {
                    setBackgroundDrawableResource(android.R.color.transparent)
                    val metrics = activity.resources.displayMetrics
                    setLayout(
                        (metrics.widthPixels * 0.94f).toInt(),
                        (metrics.heightPixels * 0.88f).toInt()
                    )
                }
            }
        }

        private fun roundedSurface(color: Int, radius: Int): GradientDrawable =
            GradientDrawable().apply {
                setColor(color)
                cornerRadius = units.layout(radius).toFloat()
            }

        private fun buildSurface(): LinearLayout {
            val pickerSurface = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    units.layout(24),
                    units.layout(18),
                    units.layout(24),
                    units.layout(20)
                )
                background = roundedSurface(AutomotiveDesign.SURFACE, 24)
            }
            pickerSurface.addView(buildHeader())
            pickerSurface.addView(
                TextView(activity).apply {
                    setText(R.string.automotive_theme_picker_instruction)
                    textSize = if (host != null && host.id != View.NO_ID || host != null) 20f else 16f
                    setTextColor(AutomotiveDesign.MUTED)
                    minimumHeight = units.layout(28)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val choiceColumn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            for (preset in AppearanceTheme.presets) {
                val choice = ThemeRow(activity, preset).apply {
                    isFocusable = true
                    setOnClickListener { selectPreset(preset) }
                }
                presetChoices.add(choice)
                choiceColumn.addView(
                    choice,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        units.layout(62)
                    ).apply {
                        bottomMargin = units.layout(8)
                    }
                )
            }

            val choiceScroll = ScrollView(activity).apply {
                isFillViewport = false
                clipToPadding = false
                addView(choiceColumn)
            }
            pickerSurface.addView(
                choiceScroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                ).apply {
                    topMargin = units.layout(12)
                }
            )
            return pickerSurface
        }

        private fun buildHeader(): LinearLayout {
            val largeScale = host != null
            val headingRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = units.layout(if (largeScale) AutomotiveDesign.LARGE_MANAGEMENT_HEADER_HEIGHT_DP else 52)
            }
            headingRow.addView(
                TextView(activity).apply {
                    setText(R.string.automotive_theme_picker_title)
                    textSize = if (largeScale) AutomotiveDesign.LARGE_MANAGEMENT_LABEL_SP else 27f
                    setTextColor(AutomotiveDesign.TEXT)
                    setTypeface(null, Typeface.BOLD)
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            doneButton = TextView(activity).apply {
                setText(R.string.automotive_theme_picker_done)
                textSize = if (largeScale) AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP else AutomotiveDesign.BUTTON_TEXT_SP
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = units.layout(if (largeScale) AutomotiveDesign.LARGE_MANAGEMENT_ACTION_HEIGHT_DP else 48)
                setPadding(units.layout(24), units.layout(8), units.layout(24), units.layout(8))
                AutomotiveDesign.exposeButtonRole(this)
                setOnClickListener { dismiss(notifyClosed = true) }
            }
            headingRow.addView(
                doneButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            return headingRow
        }

        private fun selectPreset(preset: AppearanceTheme.Preset) {
            if (dismissalComplete) return
            AppearanceTheme.select(activity, preset.id)
            refreshSelection()
            changed()
        }

        private fun refreshSelection() {
            val selectedPreset = AppearanceTheme.current(activity)
            doneButton.setTextColor(selectedPreset.onAccent)
            doneButton.background = AutomotiveDesign.rippleSurface(
                activity,
                selectedPreset.accent,
                radiusDp = 22,
                darkRipple = true
            )
            presetChoices.forEach { choice ->
                choice.bindSelection(choice.preset.id == selectedPreset.id)
            }
        }
    }

    /** Draws preset samples; persistence and click handling belong to the session. */
    private class ThemeRow(
        activity: Activity,
        val preset: AppearanceTheme.Preset
    ) : View(activity) {
        private val units = DisplayUnits(resources)
        private val previewInk = Paint(Paint.ANTI_ALIAS_FLAG)
        private val transportOutline = Path()
        private val selectionOutline = Path()
        private val heartOutline = PathParser.createPathFromPathData(
            "M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06" +
                "a5.5 5.5 0 0 0-7.78 7.78L12 21.23l8.84-8.84" +
                "a5.5 5.5 0 0 0 0-7.78Z"
        )

        fun bindSelection(selected: Boolean) {
            isSelected = selected
            val description = if (selected) {
                R.string.automotive_theme_picker_selected_description
            } else {
                R.string.automotive_theme_picker_choice_description
            }
            contentDescription = context.getString(description, preset.name)
            invalidate()
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.RadioButton"
            info.isCheckable = true
            info.isChecked = isSelected
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val midpoint = height / 2f
            drawChoiceSurface(canvas)
            drawTransportSamples(canvas, midpoint)
            drawEnabledToggle(canvas, midpoint)
            drawHeartSample(canvas, midpoint)
            if (isSelected) drawSelectionMark(canvas, midpoint)
        }

        private fun previewX(position: Float): Float = width * (position / 672f)

        private fun fillWith(color: Int) {
            previewInk.style = Paint.Style.FILL
            previewInk.color = color
        }

        override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            invalidate()
        }

        override fun dispatchSetPressed(pressed: Boolean) {
            super.dispatchSetPressed(pressed)
            invalidate()
        }

        private fun drawChoiceSurface(canvas: Canvas) {
            fillWith(
                if (isSelected) AutomotiveDesign.FIELD else AutomotiveDesign.CONTROL
            )
            val corner = units.pixels(16f)
            canvas.drawRoundRect(
                0f, 0f, width.toFloat(), height.toFloat(),
                corner, corner, previewInk
            )
            if (isPressed) {
                fillWith(AutomotiveDesign.RIPPLE_LIGHT)
                canvas.drawRoundRect(
                    0f, 0f, width.toFloat(), height.toFloat(),
                    corner, corner, previewInk
                )
            }

            previewInk.style = Paint.Style.STROKE
            previewInk.strokeWidth = units.pixels(
                when {
                    isFocused -> 3f
                    isSelected -> 2f
                    else -> 1f
                }
            )
            previewInk.strokeCap = Paint.Cap.BUTT
            previewInk.strokeJoin = Paint.Join.MITER
            previewInk.color = when {
                isFocused -> AutomotiveDesign.TEXT
                isSelected -> preset.accent
                else -> AutomotiveDesign.BORDER
            }
            val inset = previewInk.strokeWidth / 2f
            canvas.drawRoundRect(
                inset, inset, width - inset, height - inset,
                corner, corner, previewInk
            )
        }

        private fun drawTransportSamples(canvas: Canvas, midpoint: Float) {
            val playCenter = previewX(43f)
            val pauseCenter = previewX(111f)
            val discRadius = units.pixels(24f)
            fillWith(preset.accent)
            canvas.drawCircle(playCenter, midpoint, discRadius, previewInk)
            canvas.drawCircle(pauseCenter, midpoint, discRadius, previewInk)

            fillWith(preset.onAccent)
            transportOutline.rewind()
            transportOutline.moveTo(
                playCenter - units.pixels(5f),
                midpoint - units.pixels(9f)
            )
            transportOutline.lineTo(playCenter + units.pixels(9f), midpoint)
            transportOutline.lineTo(
                playCenter - units.pixels(5f),
                midpoint + units.pixels(9f)
            )
            transportOutline.close()
            canvas.drawPath(transportOutline, previewInk)

            val barTop = midpoint - units.pixels(9f)
            val barBottom = midpoint + units.pixels(9f)
            val barCorner = units.pixels(1f)
            canvas.drawRoundRect(
                pauseCenter - units.pixels(6f), barTop,
                pauseCenter - units.pixels(2f), barBottom,
                barCorner, barCorner, previewInk
            )
            canvas.drawRoundRect(
                pauseCenter + units.pixels(2f), barTop,
                pauseCenter + units.pixels(6f), barBottom,
                barCorner, barCorner, previewInk
            )
        }

        private fun drawEnabledToggle(canvas: Canvas, midpoint: Float) {
            val toggleCenter = previewX(214f)
            val halfWidth = units.pixels(29f)
            val halfHeight = units.pixels(15f)
            fillWith(preset.accent)
            canvas.drawRoundRect(
                toggleCenter - halfWidth, midpoint - halfHeight,
                toggleCenter + halfWidth, midpoint + halfHeight,
                halfHeight, halfHeight, previewInk
            )
            fillWith(AutomotiveDesign.FIELD)
            canvas.drawCircle(
                toggleCenter + units.pixels(15f),
                midpoint,
                units.pixels(11f),
                previewInk
            )
        }

        private fun drawHeartSample(canvas: Canvas, midpoint: Float) {
            val outline = heartOutline ?: return
            val savedCanvas = canvas.save()
            canvas.translate(
                previewX(303f) - units.pixels(12f),
                midpoint - units.pixels(12f)
            )
            val iconScale = units.pixels(1f)
            canvas.scale(iconScale, iconScale)
            fillWith(preset.accent)
            canvas.drawPath(outline, previewInk)
            canvas.restoreToCount(savedCanvas)
        }

        private fun drawSelectionMark(canvas: Canvas, midpoint: Float) {
            val markerCenter = previewX(616f)
            fillWith(preset.accent)
            canvas.drawCircle(markerCenter, midpoint, units.pixels(14f), previewInk)

            previewInk.color = preset.onAccent
            previewInk.style = Paint.Style.STROKE
            previewInk.strokeWidth = units.pixels(2f)
            previewInk.strokeCap = Paint.Cap.ROUND
            previewInk.strokeJoin = Paint.Join.ROUND
            selectionOutline.rewind()
            selectionOutline.moveTo(markerCenter - units.pixels(5f), midpoint)
            selectionOutline.lineTo(
                markerCenter - units.pixels(1f),
                midpoint + units.pixels(4f)
            )
            selectionOutline.lineTo(
                markerCenter + units.pixels(6f),
                midpoint - units.pixels(4f)
            )
            canvas.drawPath(selectionOutline, previewInk)
        }
    }
}
