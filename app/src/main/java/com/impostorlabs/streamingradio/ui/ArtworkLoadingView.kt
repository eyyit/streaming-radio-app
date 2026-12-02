package com.impostorlabs.streamingradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.graphics.PathParser
import kotlin.math.ceil

/** Rotates the approved refresh arc as its arrow retracts during artwork work. */
open class ArtworkLoadingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {
    // Some callers control loading solely through visibility.
    private var pendingLoading = true
    private var haltedByActivity = false
    private var refreshGlyph: RefreshMorphDrawable? = null

    init {
        scaleType = ScaleType.CENTER
        refreshGlyph = RefreshMorphDrawable(resources.displayMetrics.density)
        setImageDrawable(refreshGlyph)
    }

    fun setLoading(value: Boolean) {
        pendingLoading = value
        updateAnimationState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimationState()
    }

    override fun onDetachedFromWindow() {
        refreshGlyph?.suspendAnimation(pendingLoading)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimationState()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimationState()
    }

    fun stopForActivity() {
        haltedByActivity = true
        refreshGlyph?.suspendAnimation(pendingLoading)
    }

    fun resumeForActivity() {
        haltedByActivity = false
        updateAnimationState()
    }

    private fun updateAnimationState() {
        val glyph = refreshGlyph ?: return
        val canAnimate = isAttachedToWindow &&
            isShown &&
            windowVisibility == VISIBLE &&
            !haltedByActivity

        if (canAnimate) {
            glyph.setLoading(pendingLoading)
            return
        }
        glyph.suspendAnimation(pendingLoading)
    }
}

private class RefreshMorphDrawable(density: Float) : Drawable() {
    // The approved contour separates at the straight segment leading to the arrow.
    private val arcContour = PathParser.createPathFromPathData(
        "M20.457,15.078A9,9 0,1 1,12 3c2.52,0 4.93,1 6.74,2.74",
    )!!
    private val arrowContour = PathParser.createPathFromPathData("M21,3v5h-5")!!
    private val refreshContour = PathParser.createPathFromPathData(
        "M20.457,15.078A9,9 0,1 1,12 3c2.52,0 4.93,1 6.74,2.74L21,8 M21,3v5h-5",
    )!!
    private val extendedArc = Path()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val intrinsicEdge = (19f * density + .5f).toInt()

    private var arrowScale = 1f
    private var rotationDegrees = 0f
    private var requestedLoading = false
    private var animationActive = false
    private var rotationAnimator: ValueAnimator? = null
    private var shapeAnimator: ValueAnimator? = null
    private var opacityAlpha = 255

    fun setLoading(loading: Boolean) {
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            suspendAnimation(loading)
            return
        }
        if (animationActive && requestedLoading == loading) return

        requestedLoading = loading
        animationActive = true
        shapeAnimator?.cancel()

        val initialScale = arrowScale
        val initialRotation = rotationDegrees
        rotationAnimator?.cancel()

        if (loading) {
            rotationAnimator = ValueAnimator.ofFloat(
                initialRotation,
                initialRotation + 360f,
            ).apply {
                duration = 1620L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { frame ->
                    rotationDegrees = (frame.animatedValue as Float) % 360f
                    invalidateSelf()
                }
                start()
            }
        }

        val restingRotation = ceil(initialRotation / 360f) * 360f
        val restingScale = if (loading) 0f else 1f
        shapeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = LinearInterpolator()
            addUpdateListener { frame ->
                val progress = frame.animatedValue as Float
                val blend = progress * progress * (3f - 2f * progress)
                arrowScale = initialScale + (restingScale - initialScale) * blend
                if (!loading) {
                    rotationDegrees = initialRotation +
                        (restingRotation - initialRotation) * blend
                }
                invalidateSelf()
            }
            start()
        }
    }

    fun suspendAnimation(loading: Boolean) {
        rotationAnimator?.cancel()
        shapeAnimator?.cancel()
        rotationAnimator = null
        shapeAnimator = null
        animationActive = false
        requestedLoading = loading
        arrowScale = if (loading) 0f else 1f
        rotationDegrees = 0f
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val viewportSave = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        canvas.rotate(rotationDegrees, 12f, 12f)

        drawContour(canvas, 0x99000000.toInt(), 3.5f, .555f + .445f * arrowScale)
        drawContour(canvas, 0xfff5f2f3.toInt(), 2f, .8f + .2f * arrowScale)

        canvas.restoreToCount(viewportSave)
    }

    private fun configureStroke(color: Int, width: Float, opacity: Float) {
        strokePaint.apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = width
            this.color = color
            alpha = ((color ushr 24) * opacity * opacityAlpha / 255f).toInt()
        }
    }

    private fun drawContour(canvas: Canvas, color: Int, width: Float, opacity: Float) {
        configureStroke(color, width, opacity)

        when {
            arrowScale == 1f -> canvas.drawPath(refreshContour, strokePaint)
            arrowScale <= 0f -> canvas.drawPath(arcContour, strokePaint)
            else -> drawRetractingArrow(canvas)
        }
    }

    private fun drawRetractingArrow(canvas: Canvas) {
        val tipX = 18.74f + 2.26f * arrowScale
        val tipY = 5.74f + 2.26f * arrowScale

        extendedArc.rewind()
        extendedArc.addPath(arcContour)
        extendedArc.lineTo(tipX, tipY)
        canvas.drawPath(extendedArc, strokePaint)

        val arrowSave = canvas.save()
        canvas.translate(tipX, tipY)
        canvas.scale(arrowScale, arrowScale)
        canvas.translate(-21f, -8f)
        canvas.drawPath(arrowContour, strokePaint)
        canvas.restoreToCount(arrowSave)
    }

    override fun getIntrinsicWidth() = intrinsicEdge

    override fun getIntrinsicHeight() = intrinsicEdge

    override fun setAlpha(alpha: Int) {
        opacityAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Drawable opacity is unused")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
