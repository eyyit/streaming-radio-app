package com.impostorlabs.streamingradio.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.animation.PathInterpolator
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders decoded station and track bitmaps inside a uniform square canvas.
 *
 * Full-bleed opaque square covers fill edge-to-edge cleanly, while non-square,
 * transparent-edge, or small station logos sit centered on an edge-matched
 * ambient backdrop so every artwork surface shares one consistent silhouette
 * with zero letterbox stripes or scale jumps during transitions.
 */
internal class FramedArtworkDrawable(
    resources: Resources,
    bitmap: Bitmap
) : BitmapDrawable(resources, bitmap) {

    private data class FrameStyle(
        val isNonSquare: Boolean,
        val hasTransparentPerimeter: Boolean,
        val isSmallSource: Boolean,
        val backdropColor: Int,
        val uniformPerimeter: Boolean,
        val useVignette: Boolean
    )

    private val style: FrameStyle = analyzeBitmap(bitmap)
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val srcRect = Rect()
    private val dstRect = RectF()
    private var lastVignetteW = 0
    private var lastVignetteH = 0
    private var drawAlpha = 255

    override fun getIntrinsicWidth(): Int = -1
    override fun getIntrinsicHeight(): Int = -1

    internal val backdropColorForTest: Int get() = style.backdropColor

    internal fun shouldFrameForBoundsForTest(bw: Int, bh: Int): Boolean {
        val bmp = bitmap ?: return false
        val canvasMin = min(bw, bh)
        val sourceMax = max(bmp.width, bmp.height)
        val upscaleHeavy = style.isSmallSource && canvasMin > sourceMax * SMALL_SOURCE_UPSCALE_TRIGGER
        return style.isNonSquare || style.hasTransparentPerimeter || upscaleHeavy
    }

    override fun setAlpha(alpha: Int) {
        drawAlpha = alpha.coerceIn(0, 255)
        imagePaint.alpha = drawAlpha
        backdropPaint.alpha = drawAlpha
        invalidateSelf()
    }

    override fun getAlpha(): Int = drawAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        imagePaint.colorFilter = colorFilter
        backdropPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val bmp = bitmap ?: return
        if (bmp.isRecycled) return
        val bw = bounds.width()
        val bh = bounds.height()
        if (bw <= 0 || bh <= 0) return

        val sw = bmp.width
        val sh = bmp.height
        if (sw <= 0 || sh <= 0) return

        val canvasMin = min(bw, bh)
        val sourceMax = max(sw, sh)
        val upscaleHeavy = style.isSmallSource && canvasMin > sourceMax * SMALL_SOURCE_UPSCALE_TRIGGER
        val shouldFrame = style.isNonSquare || style.hasTransparentPerimeter || upscaleHeavy

        val save = canvas.save()
        canvas.clipRect(bounds)

        if (!shouldFrame) {
            drawCenterCrop(canvas, bmp, sw, sh, bw, bh)
            canvas.restoreToCount(save)
            return
        }

        // 1. Edge-matched ambient stage fill
        backdropPaint.color = style.backdropColor
        backdropPaint.alpha = drawAlpha
        canvas.drawRect(bounds, backdropPaint)

        if (style.useVignette && drawAlpha > 0) {
            if (lastVignetteW != bw || lastVignetteH != bh) {
                lastVignetteW = bw
                lastVignetteH = bh
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                val radius = max(bw, bh) * 0.78f
                val edgeTint = if (isLightColor(style.backdropColor)) {
                    Color.argb(18, 0, 0, 0)
                } else {
                    Color.argb(46, 0, 0, 0)
                }
                vignettePaint.shader = RadialGradient(
                    cx,
                    cy,
                    radius.coerceAtLeast(1f),
                    intArrayOf(Color.TRANSPARENT, edgeTint),
                    floatArrayOf(0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            vignettePaint.alpha = drawAlpha
            canvas.drawRect(bounds, vignettePaint)
        }

        // 2. Clean centered fit inside the rounded stage
        val insetFraction = when {
            upscaleHeavy -> SMALL_HERO_INSET_FRACTION
            style.hasTransparentPerimeter -> TRANSPARENT_INSET_FRACTION
            style.uniformPerimeter -> 0f
            else -> MIXED_EDGE_INSET_FRACTION
        }
        val availW = bw * (1f - insetFraction * 2f)
        val availH = bh * (1f - insetFraction * 2f)
        var scale = min(availW / sw.toFloat(), availH / sh.toFloat())
        if (upscaleHeavy) {
            // Keep genuinely small station icons crisp & balanced inside large hero squares
            // instead of blowing them up into blurry full-bleed tiles.
            val maxComfortableScale = (canvasMin * MAX_SMALL_ICON_FILL_RATIO) / sourceMax.toFloat()
            scale = min(scale, maxComfortableScale.coerceAtLeast(1f))
        }
        val drawW = sw * scale
        val drawH = sh * scale
        val left = bounds.left + (bw - drawW) / 2f
        val top = bounds.top + (bh - drawH) / 2f
        srcRect.set(0, 0, sw, sh)
        dstRect.set(left, top, left + drawW, top + drawH)
        imagePaint.alpha = drawAlpha
        canvas.drawBitmap(bmp, srcRect, dstRect, imagePaint)

        canvas.restoreToCount(save)
    }

    private fun drawCenterCrop(canvas: Canvas, bmp: Bitmap, sw: Int, sh: Int, bw: Int, bh: Int) {
        val scale = max(bw.toFloat() / sw, bh.toFloat() / sh)
        val drawW = sw * scale
        val drawH = sh * scale
        val left = bounds.left + (bw - drawW) / 2f
        val top = bounds.top + (bh - drawH) / 2f
        srcRect.set(0, 0, sw, sh)
        dstRect.set(left, top, left + drawW, top + drawH)
        imagePaint.alpha = drawAlpha
        canvas.drawBitmap(bmp, srcRect, dstRect, imagePaint)
    }

    internal companion object {
        private const val NON_SQUARE_RATIO_THRESHOLD = 1.12f
        private const val SMALL_SOURCE_EDGE_PX = 220
        private const val SMALL_SOURCE_UPSCALE_TRIGGER = 1.65f
        private const val MAX_SMALL_ICON_FILL_RATIO = 0.72f
        private const val SMALL_HERO_INSET_FRACTION = 0.12f
        private const val TRANSPARENT_INSET_FRACTION = 0.09f
        private const val MIXED_EDGE_INSET_FRACTION = 0.04f
        private const val DEFAULT_DARK_STAGE = 0xFF1A1E25.toInt()
        private const val DEFAULT_LIGHT_STAGE = 0xFFEAECEF.toInt()

        private fun analyzeBitmap(bitmap: Bitmap): FrameStyle {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0 || bitmap.isRecycled) {
                return FrameStyle(
                    isNonSquare = false,
                    hasTransparentPerimeter = false,
                    isSmallSource = false,
                    backdropColor = DEFAULT_DARK_STAGE,
                    uniformPerimeter = false,
                    useVignette = false
                )
            }
            val ratio = max(w, h).toFloat() / min(w, h).toFloat()
            val isNonSquare = ratio > NON_SQUARE_RATIO_THRESHOLD
            val isSmallSource = min(w, h) < SMALL_SOURCE_EDGE_PX

            val perimeterSamples = samplePerimeter(bitmap)
            var transparentCount = 0
            val opaquePerimeter = mutableListOf<Int>()
            for (px in perimeterSamples) {
                if (Color.alpha(px) < 235) {
                    transparentCount++
                } else {
                    opaquePerimeter.add(Color.rgb(Color.red(px), Color.green(px), Color.blue(px)))
                }
            }
            val hasTransparentPerimeter = perimeterSamples.isNotEmpty() &&
                transparentCount * 4 >= perimeterSamples.size

            val backdropColor: Int
            val uniformPerimeter: Boolean
            val useVignette: Boolean

            if (!hasTransparentPerimeter && opaquePerimeter.isNotEmpty()) {
                val median = medianColor(opaquePerimeter)
                val closeCount = opaquePerimeter.count { colorDistance(it, median) <= 36 }
                uniformPerimeter = closeCount * 10 >= opaquePerimeter.size * 7
                backdropColor = if (uniformPerimeter) {
                    median
                } else {
                    // Gently darken mixed-edge artwork backdrops so the centered logo pops calmly
                    blendColors(median, DEFAULT_DARK_STAGE, 0.55f)
                }
                // Uniform-edge logos (black, white, or solid brand color) blend 100% seamlessly
                // into their edge-matched backdrop with no vignette seam at the image boundary.
                useVignette = !uniformPerimeter
            } else {
                uniformPerimeter = false
                backdropColor = chooseTransparentStageColor(bitmap)
                useVignette = true
            }

            return FrameStyle(
                isNonSquare = isNonSquare,
                hasTransparentPerimeter = hasTransparentPerimeter,
                isSmallSource = isSmallSource,
                backdropColor = backdropColor,
                uniformPerimeter = uniformPerimeter,
                useVignette = useVignette
            )
        }

        private fun samplePerimeter(bitmap: Bitmap): IntArray {
            val w = bitmap.width
            val h = bitmap.height
            val steps = 6
            val out = ArrayList<Int>(steps * 4)
            val maxX = w - 1
            val maxY = h - 1
            for (i in 0 until steps) {
                val x = (i * maxX) / (steps - 1).coerceAtLeast(1)
                val y = (i * maxY) / (steps - 1).coerceAtLeast(1)
                out.add(bitmap.getPixel(x, 0))
                out.add(bitmap.getPixel(x, maxY))
                out.add(bitmap.getPixel(0, y))
                out.add(bitmap.getPixel(maxX, y))
            }
            return out.toIntArray()
        }

        private fun chooseTransparentStageColor(bitmap: Bitmap): Int {
            val w = bitmap.width
            val h = bitmap.height
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var lumaSum = 0.0
            var count = 0
            val grid = 5
            for (gx in 1..grid) {
                val x = (w * gx) / (grid + 1)
                for (gy in 1..grid) {
                    val y = (h * gy) / (grid + 1)
                    val px = bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
                    if (Color.alpha(px) >= 180) {
                        val r = Color.red(px)
                        val g = Color.green(px)
                        val b = Color.blue(px)
                        rSum += r
                        gSum += g
                        bSum += b
                        lumaSum += luma(px)
                        count++
                    }
                }
            }
            if (count == 0) return DEFAULT_DARK_STAGE
            val avgLuma = lumaSum / count
            if (avgLuma < 0.36) {
                return DEFAULT_LIGHT_STAGE
            }
            val avgColor = Color.rgb((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
            return blendColors(DEFAULT_DARK_STAGE, avgColor, 0.22f)
        }

        private fun medianColor(colors: List<Int>): Int {
            val rs = colors.map { Color.red(it) }.sorted()
            val gs = colors.map { Color.green(it) }.sorted()
            val bs = colors.map { Color.blue(it) }.sorted()
            val mid = colors.size / 2
            return Color.rgb(rs[mid], gs[mid], bs[mid])
        }

        private fun colorDistance(a: Int, b: Int): Int =
            abs(Color.red(a) - Color.red(b)) +
                abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b))

        private fun luma(color: Int): Float =
            (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f

        private fun isLightColor(color: Int): Boolean = luma(color) > 0.65f

        private fun blendColors(from: Int, to: Int, ratio: Float): Int {
            val clamped = ratio.coerceIn(0f, 1f)
            val inv = 1f - clamped
            val r = (Color.red(from) * inv + Color.red(to) * clamped).roundToInt().coerceIn(0, 255)
            val g = (Color.green(from) * inv + Color.green(to) * clamped).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(from) * inv + Color.blue(to) * clamped).roundToInt().coerceIn(0, 255)
            return Color.rgb(r, g, b)
        }
    }
}

/**
 * Dual-layer ease-out artwork crossfade. Keeps the previous artwork fully opaque
 * underneath while gently dissolving the incoming artwork from 0% to 100% on top,
 * preventing any flash-to-black or abrupt frame snap.
 */
internal class CrossfadeArtworkDrawable(
    previous: Drawable,
    val targetDrawable: Drawable,
    private val durationMs: Long = DEFAULT_DURATION_MS
) : Drawable() {

    private val outgoing: Drawable = unwrap(previous) ?: previous
    private var progress: Float = 0f
    private var masterAlpha: Int = 255
    private var animator: ValueAnimator? = null
    private var finished: Boolean = false

    override fun getIntrinsicWidth(): Int = -1
    override fun getIntrinsicHeight(): Int = -1

    override fun draw(canvas: Canvas) {
        val bw = bounds.width()
        val bh = bounds.height()
        if (bw <= 0 || bh <= 0) return

        val save = canvas.save()
        canvas.clipRect(bounds)

        if (progress < 1f && isDrawableUsable(outgoing)) {
            drawFitted(canvas, outgoing, masterAlpha)
        }
        val incomingAlpha = (progress * masterAlpha).roundToInt().coerceIn(0, 255)
        if (incomingAlpha > 0 && isDrawableUsable(targetDrawable)) {
            drawFitted(canvas, targetDrawable, incomingAlpha)
        }

        canvas.restoreToCount(save)
    }

    private fun drawFitted(canvas: Canvas, drawable: Drawable, alpha: Int) {
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        drawable.alpha = alpha
        if (iw <= 0 || ih <= 0) {
            drawable.bounds = bounds
            drawable.draw(canvas)
            return
        }
        val bw = bounds.width().toFloat()
        val bh = bounds.height().toFloat()
        val scale = max(bw / iw.toFloat(), bh / ih.toFloat())
        val dw = iw * scale
        val dh = ih * scale
        val left = bounds.left + ((bw - dw) / 2f).roundToInt()
        val top = bounds.top + ((bh - dh) / 2f).roundToInt()
        drawable.setBounds(left, top, left + dw.roundToInt(), top + dh.roundToInt())
        drawable.draw(canvas)
    }

    private fun isDrawableUsable(drawable: Drawable): Boolean =
        drawable !is BitmapDrawable || (drawable.bitmap != null && !drawable.bitmap.isRecycled)

    override fun setAlpha(alpha: Int) {
        masterAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        outgoing.colorFilter = colorFilter
        targetDrawable.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Drawable opacity is unused")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    fun startOn(target: ImageView) {
        target.setImageDrawable(this)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = EASE_OUT
            addUpdateListener { anim ->
                progress = (anim.animatedValue as Float).coerceIn(0f, 1f)
                invalidateSelf()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    completeOn(target)
                }

                override fun onAnimationCancel(animation: Animator) {
                    finished = true
                    animator = null
                }
            })
            start()
        }
    }

    fun finishImmediately(target: ImageView?) {
        if (finished) return
        finished = true
        animator?.cancel()
        animator = null
        progress = 1f
        targetDrawable.alpha = 255
        if (target != null && target.drawable === this) {
            target.setImageDrawable(targetDrawable)
        }
    }

    private fun completeOn(target: ImageView) {
        if (finished) return
        finished = true
        animator = null
        progress = 1f
        targetDrawable.alpha = 255
        if (target.drawable === this) {
            target.setImageDrawable(targetDrawable)
        }
    }

    fun cancel() {
        finished = true
        animator?.cancel()
        animator = null
        targetDrawable.alpha = 255
    }

    companion object {
        const val DEFAULT_DURATION_MS = 380L
        const val ROW_DURATION_MS = 320L
        private val EASE_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)

        fun unwrap(drawable: Drawable?): Drawable? =
            if (drawable is CrossfadeArtworkDrawable) drawable.targetDrawable else drawable

        fun cancelOn(target: ImageView) {
            (target.drawable as? CrossfadeArtworkDrawable)?.cancel()
        }

        fun finishOn(target: ImageView) {
            (target.drawable as? CrossfadeArtworkDrawable)?.finishImmediately(target)
        }

        fun transition(
            target: ImageView,
            next: Drawable,
            durationMs: Long = DEFAULT_DURATION_MS
        ) {
            val previous = target.drawable
            if (previous == null ||
                !target.isAttachedToWindow ||
                !ValueAnimator.areAnimatorsEnabled() ||
                durationMs <= 0L
            ) {
                cancelOn(target)
                next.alpha = 255
                target.setImageDrawable(next)
                return
            }
            val unwrappedPrev = unwrap(previous) ?: previous
            cancelOn(target)
            if (unwrappedPrev === next) {
                next.alpha = 255
                target.setImageDrawable(next)
                return
            }
            val crossfade = CrossfadeArtworkDrawable(unwrappedPrev, next, durationMs)
            crossfade.startOn(target)
        }
    }
}
