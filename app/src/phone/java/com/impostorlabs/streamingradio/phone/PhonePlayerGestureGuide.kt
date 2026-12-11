package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.impostorlabs.streamingradio.data.AppearanceTheme

internal class PhonePlayerGestureGuide(
    context: Context,
    private val artwork: View,
    onDismiss: () -> Unit
) : FrameLayout(context) {
    private val guideTheme = AppearanceTheme.current(context)
    private val guideArtworkBounds = RectF()
    private val guideArtworkWindowPosition = IntArray(2)
    private val guideWindowPosition = IntArray(2)
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val guideScrimPath = Path()
    private val guideArrowPath = Path()
    private val guideSideMargin = dp(24)
    private val guideInstructionCard = ScrollView(context).apply {
        background = PhoneUi.shape(context, PhoneUi.SURFACE, 20)
        isFillViewport = true
        addView(PhoneUi.column(context).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            addView(PhoneUi.heading(context, "Player gestures"))
            addView(PhoneUi.gap(context, 12))
            instruction("← / →", "Swipe left for next, right for previous")
            addView(PhoneUi.gap(context, 8))
            instruction("↑ / ↓", "Swipe up or down to open the library")
            addView(PhoneUi.gap(context, 18))
            addView(
                PhoneUi.button(context, "Got it", primary = true, action = onDismiss).apply {
                    setTextColor(guideTheme.onAccent)
                    setTypeface(typeface, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(-1, -2)
            )
        })
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        ViewCompat.setAccessibilityPaneTitle(this, "Player gestures")
        addView(guideInstructionCard)
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            requestLayout()
            insets
        }
    }

    private fun LinearLayout.instruction(symbol: String, message: String) {
        val guideAccent = AppearanceTheme.current(context).accent
        val instructionRow = PhoneUi.row(context).apply {
            addView(
                PhoneUi.text(context, symbol, 16f).apply {
                    gravity = Gravity.CENTER
                    setTextColor(guideAccent)
                    background = PhoneUi.shape(context, PhoneUi.CONTROL, 8)
                    setPadding(dp(4), dp(5), dp(4), dp(5))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(57), -2)
            )
            addView(
                PhoneUi.text(context, message, 14f),
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = dp(10)
                }
            )
        }
        addView(instructionRow)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val guideMeasuredWidth = MeasureSpec.getSize(widthMeasureSpec)
        val guideMeasuredHeight = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(guideMeasuredWidth, guideMeasuredHeight)

        val guideCardWidth = (guideMeasuredWidth - 2 * guideSideMargin).coerceIn(0, dp(460))
        val guideCardHeightLimit = (guideMeasuredHeight - dp(80)).coerceAtLeast(0)
        guideInstructionCard.measure(
            MeasureSpec.makeMeasureSpec(guideCardWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(guideCardHeightLimit, MeasureSpec.AT_MOST)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        artwork.getLocationInWindow(guideArtworkWindowPosition)
        getLocationInWindow(guideWindowPosition)

        val guideArtworkLeft = (guideArtworkWindowPosition[0] - guideWindowPosition[0]).toFloat()
        val guideArtworkTop = (guideArtworkWindowPosition[1] - guideWindowPosition[1]).toFloat()
        guideArtworkBounds.set(
            guideArtworkLeft,
            guideArtworkTop,
            guideArtworkLeft + artwork.width,
            guideArtworkTop + artwork.height
        )

        val guideSystemInsets = ViewCompat.getRootWindowInsets(this)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val guideMinimumCardTop = (guideSystemInsets?.top ?: 0) + dp(8)
        val guideMaximumCardTop = (
            height - (guideSystemInsets?.bottom ?: 0) - dp(12) -
                guideInstructionCard.measuredHeight
            ).coerceAtLeast(guideMinimumCardTop)
        val guideCardTop = (guideArtworkBounds.bottom.toInt() + dp(18))
            .coerceIn(guideMinimumCardTop, guideMaximumCardTop)
        val guideCardLeft = (width - guideInstructionCard.measuredWidth) / 2

        guideInstructionCard.layout(
            guideCardLeft,
            guideCardTop,
            guideCardLeft + guideInstructionCard.measuredWidth,
            guideCardTop + guideInstructionCard.measuredHeight
        )
    }

    override fun onDraw(canvas: Canvas) {
        drawGuideSpotlight(canvas)

        val guideDiagramScale =
            minOf(guideArtworkBounds.width(), guideArtworkBounds.height()) / 280f
        if (guideDiagramScale <= 0f) return

        val guideCanvasCheckpoint = canvas.save()
        try {
            canvas.translate(guideArtworkBounds.centerX(), guideArtworkBounds.centerY())
            canvas.scale(guideDiagramScale, guideDiagramScale)

            val guideAccent = AppearanceTheme.current(context).accent
            guidePaint.color = PhoneUi.SURFACE
            canvas.drawRoundRect(-87f, -93f, 87f, 93f, 23f, 23f, guidePaint)

            drawArrow(canvas, -1f, 0f, guideAccent)
            drawArrow(canvas, 1f, 0f, guideAccent)
            drawArrow(canvas, 0f, -1f, PhoneUi.TEXT)
            drawArrow(canvas, 0f, 1f, PhoneUi.TEXT)

            guidePaint.style = Paint.Style.STROKE
            guidePaint.strokeWidth = 2f
            canvas.drawCircle(0f, 0f, 8f, guidePaint)
            guidePaint.style = Paint.Style.FILL
            guidePaint.textAlign = Paint.Align.CENTER
            guidePaint.textSize = (12f * resources.configuration.fontScale).coerceIn(12f, 18f)
            canvas.drawText("Start on the cover art", 0f, 78f, guidePaint)
        } finally {
            canvas.restoreToCount(guideCanvasCheckpoint)
        }
    }

    private fun drawGuideSpotlight(canvas: Canvas) {
        val guideCornerRadius = dp(16).toFloat()
        guideScrimPath.apply {
            rewind()
            fillType = Path.FillType.EVEN_ODD
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRoundRect(
                guideArtworkBounds,
                guideCornerRadius,
                guideCornerRadius,
                Path.Direction.CW
            )
        }
        guidePaint.color = 0xb307090d.toInt()
        canvas.drawPath(guideScrimPath, guidePaint)

        guidePaint.color = 0x38070c17
        canvas.drawRoundRect(
            guideArtworkBounds,
            guideCornerRadius,
            guideCornerRadius,
            guidePaint
        )

        guidePaint.style = Paint.Style.STROKE
        guidePaint.strokeWidth = dp(2).toFloat()
        guidePaint.color = AppearanceTheme.current(context).accent
        canvas.drawRoundRect(
            guideArtworkBounds,
            guideCornerRadius,
            guideCornerRadius,
            guidePaint
        )
        guidePaint.style = Paint.Style.FILL
    }

    private fun drawArrow(canvas: Canvas, x: Float, y: Float, color: Int) {
        guideArrowPath.apply {
            rewind()
            moveTo(x * 18, y * 18)
            lineTo(x * 64, y * 64)
            moveTo(x * 54 - y * 9, y * 54 + x * 9)
            lineTo(x * 64, y * 64)
            lineTo(x * 54 + y * 9, y * 54 - x * 9)
        }
        guidePaint.apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(guideArrowPath, guidePaint)
        guidePaint.style = Paint.Style.FILL
    }

    private fun dp(value: Int) = PhoneUi.dp(context, value)
}
