package com.impostorlabs.streamingradio.phone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.animation.doOnEnd
import androidx.core.graphics.createBitmap
import com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable
import kotlin.math.abs

/** Turns artwork within the carousel while keeping the view's touch area fixed. */
internal class PhoneCarouselArtwork @JvmOverloads constructor(
    context: Context,
    private val square: Boolean = false
) :
    AppCompatImageView(context) {
    private val carouselProjection = Matrix()
    private val carouselSourceCorners = FloatArray(8)
    private val carouselTargetCorners = FloatArray(8)
    private val carouselBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val carouselBitmapBounds = Rect()
    private val carouselClipPath = Path()
    private var restingSurface: Pair<Int?, Boolean>? = null
    private var selectedCarouselStationId: String? = null
    private var selectedCarouselStationName: String? = null
    private var carouselOffset = 0f
    private var carouselTurnStep = 0
    private var carouselExpectedStep = 0
    private var carouselExpectedUntil = 0L
    private var oldCover: Bitmap? = null
    private var dragCover: Bitmap? = null
    private var oldDrawable: Drawable? = null
    private var incomingFallback: Drawable? = null
    private var keepPreviewForTurn = false
    private var adjacentCover: Drawable? = null
    private var carouselPreviewStep = 0
    private var carouselPreviewStationId: String? = null
    private var motion: ValueAnimator? = null
    private var pendingMotionStart: Runnable? = null
    private var coverMoving = false
    private var panelMoving = false
    val isMoving: Boolean get() = coverMoving || panelMoving
    var onMotionFinished: (() -> Unit)? = null
    private var details: List<TextView> = emptyList()
    private var hiddenDetails: List<Pair<View, Int>>? = null
    private var pendingDetails: (() -> Unit)? = null
    private var artworkOverlay: View? = null
    private var overlayRoot: ViewGroup? = null
    private val artworkLocation = IntArray(2)
    private val rootLocation = IntArray(2)
    private var expandedViewport: View? = null
    private val viewportLocation = IntArray(2)
    private val carouselFaceBounds = RectF()
    private val release = Runnable { settle() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (square) {
            val side = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(side, side)
        } else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val radius = (background as? GradientDrawable)?.cornerRadius ?: PhoneUi.dp(context, 12).toFloat()
        carouselClipPath.reset()
        carouselClipPath.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
    }

    fun setAdjacentPreview(
        step: Int,
        adjacentStationId: String?,
        image: Drawable?,
    ) {
        carouselPreviewStep = step
        carouselPreviewStationId = adjacentStationId
        adjacentCover = image
        artworkOverlay?.invalidate()
        (artworkOverlay?.parent as? View)?.invalidate()
        overlayRoot?.invalidate()
        invalidate()
    }

    fun attachDetails(vararg views: TextView) {
        details = views.toList()
    }

    fun useExpandedViewport(viewport: View) {
        expandedViewport = viewport
    }

    fun displayDetails(update: () -> Unit) {
        if (isMoving) pendingDetails = update else update()
    }

    fun setPanelMoving(moving: Boolean) {
        panelMoving = moving
        syncDetailsVisibility()
    }

    private fun syncDetailsVisibility() {
        updateCoverSurface()
        if (coverMoving && !panelMoving) {
            if (artworkOverlay == null) startArtworkOverlay()
            invalidateCarousel()
        } else {
            removeArtworkOverlay()
        }
        // Panel motion supplies its own labels. Carousel turns retain the current
        // labels until the artwork settles and deferred metadata can be applied.
        if (panelMoving) {
            if (hiddenDetails != null) return
            hiddenDetails = details.map { it to it.visibility }
            details.filter { it.visibility == View.VISIBLE }.forEach { it.visibility = View.INVISIBLE }
        } else {
            hiddenDetails?.forEach { (view, visibility) -> view.visibility = visibility }
            hiddenDetails = null
            if (!coverMoving) {
                val update = pendingDetails
                pendingDetails = null
                update?.invoke()
            }
        }
    }

    private fun startArtworkOverlay() {
        val root = rootView as? ViewGroup ?: return
        val overlay = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                getLocationOnScreen(rootLocation)
                this@PhoneCarouselArtwork.getLocationOnScreen(artworkLocation)
                val x = (artworkLocation[0] - rootLocation[0]).toFloat()
                val y = (artworkLocation[1] - rootLocation[1]).toFloat()
                val saved = canvas.save()
                canvas.translate(x, y)
                val viewport = expandedViewport
                if (viewport != null) {
                    viewport.getLocationOnScreen(viewportLocation)
                    // Include the viewport padding in the rotating face.
                    carouselFaceBounds.set(
                        -x, 0f, root.width - x,
                        maxOf(
                            this@PhoneCarouselArtwork.height.toFloat(),
                            (viewportLocation[1] + viewport.height - artworkLocation[1]).toFloat()
                        )
                    )
                    canvas.clipRect(
                        carouselFaceBounds.left,
                        maxOf(0f, (viewportLocation[1] - artworkLocation[1]).toFloat()),
                        carouselFaceBounds.right,
                        (viewportLocation[1] + viewport.height - artworkLocation[1]).toFloat()
                    )
                } else {
                    carouselFaceBounds.set(
                        0f, 0f, this@PhoneCarouselArtwork.width.toFloat(),
                        this@PhoneCarouselArtwork.height.toFloat()
                    )
                }
                drawCarousel(canvas)
                canvas.restoreToCount(saved)
            }
        }.apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layout(0, 0, root.width, root.height)
        }
        artworkOverlay = overlay
        overlayRoot = root
        root.overlay.add(overlay)
    }

    private fun removeArtworkOverlay() {
        artworkOverlay?.let { overlayRoot?.overlay?.remove(it) }
        artworkOverlay = null
        overlayRoot = null
    }

    private fun invalidateCarousel() {
        postInvalidateOnAnimation()
        artworkOverlay?.let { overlay ->
            overlay.invalidate()
            (overlay.parent as? View)?.invalidate()
        }
        overlayRoot?.postInvalidateOnAnimation()
    }

    private fun updateCoverSurface() {
        if (isMoving && restingSurface == null) {
            restingSurface = background?.alpha to clipToOutline
            background?.alpha = 0
            clipToOutline = false
        } else if (!isMoving) {
            val (alpha, clipped) = restingSurface ?: return
            restingSurface = null
            alpha?.let { background?.alpha = it }
            clipToOutline = clipped
        }
    }

    fun drag(distance: Float, enabled: Boolean, turnDistance: Float = width.toFloat()) {
        if (!canAnimate(enabled)) return
        // Let a new drag interrupt a committed turn without losing its neighbor.
        if (oldCover != null) {
            val image = adjacentCover
            val step = carouselPreviewStep
            val neighbor = carouselPreviewStationId
            reset()
            setAdjacentPreview(step, neighbor, image)
        }
        removeCallbacks(release)
        stopMotion()
        CrossfadeArtworkDrawable.finishOn(this)
        if (carouselOffset == 0f && distance != 0f && dragCover == null && drawable != null) {
            dragCover = captureCarouselArtwork()
        }
        val limit = if (adjacentCover == null) 0.82f else 1f
        carouselOffset = (distance / turnDistance.coerceAtLeast(1f)).coerceIn(-limit, limit)
        coverMoving = carouselOffset != 0f
        syncDetailsVisibility()
        invalidateCarousel()
    }

    fun expectStation(step: Int, enabled: Boolean) {
        if (!canAnimate(enabled)) return
        carouselExpectedStep = step
        carouselExpectedUntil = SystemClock.uptimeMillis() + 1_500
        removeCallbacks(release)
        postDelayed(release, 450)
    }

    fun settle() {
        if (oldCover != null) return
        if (carouselOffset != 0f) animatePosition(0f, 220)
        else if (dragCover != null) reset()
    }

    fun stationChanged(id: String?, name: String?, enabled: Boolean) {
        if (id == selectedCarouselStationId) {
            if (!name.isNullOrBlank()) selectedCarouselStationName = name
            return
        }
        val previous = selectedCarouselStationId
        val previousName = selectedCarouselStationName
        selectedCarouselStationId = id
        selectedCarouselStationName = name
        val expected = carouselExpectedStep.takeIf {
            it != 0 && SystemClock.uptimeMillis() <= carouselExpectedUntil
        }
        // Continue along the drag direction even if shuffle selects a station
        // whose queue position lies on the opposite side.
        val dragStep = dragCover?.takeIf { carouselOffset != 0f }?.let {
            if (carouselOffset > 0f) 1 else -1
        }
        val step = dragStep ?: expected ?: -1
        carouselExpectedStep = 0
        val start = carouselOffset.takeIf { it * step > 0f } ?: 0f
        val outgoing = dragCover.takeIf { start != 0f }
        val preview = adjacentCover.takeIf {
            carouselPreviewStationId == id && carouselPreviewStep == step
        }
        reset(revealDetails = false)
        CrossfadeArtworkDrawable.finishOn(this)
        val current = drawable
        val sameStationUnrequested = dragStep == null && expected == null &&
            !previousName.isNullOrBlank() && previousName.equals(name, ignoreCase = true)
        if (previous == null || id == null || sameStationUnrequested || !canAnimate(enabled) || current == null) {
            coverMoving = false
            syncDetailsVisibility()
            return
        }

        oldCover = outgoing ?: captureCarouselArtwork()
        oldDrawable = current
        incomingFallback = preview ?: name?.let(::PhoneStationArtwork)
        keepPreviewForTurn = preview != null
        carouselTurnStep = step
        carouselOffset = start
        coverMoving = true
        syncDetailsVisibility()
        // At full travel, retain the preview for one frame so the selected
        // drawable can bind before the carousel releases its deferred labels.
        val duration = if (abs(start) == 1f) 16L else (420 - abs(start) * 150).toLong()
        animatePosition(step.toFloat(), duration, committed = true)
    }

    private fun captureCarouselArtwork(): Bitmap {
        CrossfadeArtworkDrawable.finishOn(this)
        val scale = minOf(1f, 384f / maxOf(width, height))
        val bitmap = createBitmap(
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        val surface = background
        val originalAlpha = surface?.alpha
        surface?.alpha = 0
        try {
            val canvas = Canvas(bitmap).apply { scale(scale, scale) }
            canvas.clipPath(carouselClipPath)
            drawSelectedArtwork(canvas)
        } finally {
            if (originalAlpha != null) surface?.alpha = originalAlpha
        }
        return bitmap
    }

    override fun onDraw(canvas: Canvas) {
        if (artworkOverlay == null) {
            carouselFaceBounds.set(0f, 0f, width.toFloat(), height.toFloat())
            drawCarousel(canvas)
        }
    }

    // Delegate image rendering to ImageView; the carousel owns face clipping.
    @android.annotation.SuppressLint("WrongCall")
    private fun drawSelectedArtwork(canvas: Canvas) = super.onDraw(canvas)

    private fun drawCarousel(canvas: Canvas) {
        val old = oldCover
        carouselBitmapBounds.set(0, 0, width, height)
        if (old == null) {
            val frozen = dragCover
            drawCarouselFace(canvas, carouselOffset) {
                if (frozen == null) {
                    drawSelectedArtwork(canvas)
                } else {
                    canvas.drawBitmap(frozen, null, carouselBitmapBounds, carouselBitmapPaint)
                }
            }
            val step = carouselPreviewStep.takeIf { it != 0 && carouselOffset * it > 0f }
            val adjacent = adjacentCover
            if (step != null && adjacent != null) {
                drawCarouselFace(canvas, carouselOffset - step) {
                    drawCarouselPreview(canvas, adjacent)
                }
            }
            return
        }
        drawCarouselFace(canvas, carouselOffset) {
            canvas.drawBitmap(old, null, carouselBitmapBounds, carouselBitmapPaint)
        }
        drawCarouselFace(canvas, carouselOffset - carouselTurnStep) {
            val fallback = incomingFallback
            if (fallback != null && (keepPreviewForTurn || drawable == null || drawable === oldDrawable)) {
                drawCarouselPreview(canvas, fallback)
            } else drawSelectedArtwork(canvas)
        }
    }

    private fun drawCarouselPreview(canvas: Canvas, image: Drawable) {
        val sourceWidth = image.intrinsicWidth
        val sourceHeight = image.intrinsicHeight
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            image.bounds = carouselBitmapBounds
            image.draw(canvas)
            return
        }
        val scaleX = width.toFloat() / sourceWidth
        val scaleY = height.toFloat() / sourceHeight
        val scale = if (scaleType == ScaleType.CENTER_CROP) maxOf(scaleX, scaleY) else minOf(scaleX, scaleY)
        val save = canvas.save()
        canvas.translate(
            kotlin.math.round((width - sourceWidth * scale) / 2f),
            kotlin.math.round((height - sourceHeight * scale) / 2f),
        )
        canvas.scale(scale, scale)
        image.setBounds(0, 0, sourceWidth, sourceHeight)
        image.draw(canvas)
        canvas.restoreToCount(save)
    }

    private inline fun drawCarouselFace(canvas: Canvas, offset: Float, draw: () -> Unit) {
        if (abs(offset) >= 1f) return
        val face = canvas.save()
        if (offset != 0f) {
            if (square && artworkOverlay != null) {
                // Clip each face to its side of the shared carousel hinge.
                val progress = if (offset > 0f) offset else 1f + offset
                val hinge = carouselFaceBounds.left + carouselFaceBounds.width() * progress
                if (offset > 0f) {
                    canvas.clipRect(
                        hinge, carouselFaceBounds.top,
                        carouselFaceBounds.right, carouselFaceBounds.bottom
                    )
                } else {
                    canvas.clipRect(
                        carouselFaceBounds.left, carouselFaceBounds.top,
                        hinge, carouselFaceBounds.bottom
                    )
                }
            }
            canvas.concat(projectCarouselFace(offset))
        }
        val artwork = canvas.save()
        if (offset != 0f || isMoving || (clipToOutline && !canvas.isHardwareAccelerated)) {
            canvas.clipPath(carouselClipPath)
        }
        draw()
        canvas.restoreToCount(artwork)
        canvas.restoreToCount(face)
    }

    private fun projectCarouselFace(offset: Float): Matrix {
        // Both projected faces meet at one horizontal coordinate while their
        // outside edges recede according to the signed carousel offset.
        val viewportWidth = carouselFaceBounds.width()
        val viewportHeight = carouselFaceBounds.height()
        val turnDepth = abs(offset)
        val projectedWidth = viewportWidth * kotlin.math.cos(turnDepth * Math.PI / 2).toFloat()
        val projectedLeft = carouselFaceBounds.left + if (offset < 0f) {
            viewportWidth * (1f - turnDepth) - projectedWidth
        } else {
            viewportWidth * turnDepth
        }
        val projectedRight = projectedLeft + projectedWidth
        val leftRecession = viewportHeight * (0.10f * turnDepth - 0.10f * offset)
        val rightRecession = viewportHeight * (0.10f * turnDepth + 0.10f * offset)

        // Project the padded viewport as a unit to keep artwork size stable
        // when a turn begins or ends.
        carouselSourceCorners[0] = carouselFaceBounds.left
        carouselSourceCorners[2] = carouselFaceBounds.right
        carouselSourceCorners[4] = carouselFaceBounds.right
        carouselSourceCorners[5] = carouselFaceBounds.bottom
        carouselSourceCorners[6] = carouselFaceBounds.left
        carouselSourceCorners[7] = carouselFaceBounds.bottom
        carouselTargetCorners[0] = projectedLeft
        carouselTargetCorners[1] = leftRecession
        carouselTargetCorners[2] = projectedRight
        carouselTargetCorners[3] = rightRecession
        carouselTargetCorners[4] = projectedRight
        carouselTargetCorners[5] = viewportHeight - rightRecession
        carouselTargetCorners[6] = projectedLeft
        carouselTargetCorners[7] = viewportHeight - leftRecession
        carouselProjection.setPolyToPoly(carouselSourceCorners, 0, carouselTargetCorners, 0, 4)
        return carouselProjection
    }

    private fun canAnimate(enabled: Boolean) =
        enabled && ValueAnimator.areAnimatorsEnabled() && isShown && isAttachedToWindow &&
            width > 0 && height > 0

    private fun animatePosition(end: Float, durationMillis: Long, committed: Boolean = false) {
        stopMotion()
        val startOffset = carouselOffset
        val curve = if (committed) PathInterpolator(0.25f, 0.10f, 0.25f, 1f)
            else AccelerateDecelerateInterpolator()
        val totalDuration = durationMillis.coerceAtLeast(1L)
        val useClampedPacing = committed && durationMillis > 16L
        var lastTickMs = -1L
        var pacedElapsedMs = 0L
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            // Allow bounded extra wall-clock headroom when frame-delta clamping absorbs a codec hiccup.
            duration = if (useClampedPacing) totalDuration + 450L else totalDuration
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val rawFraction = if (useClampedPacing) {
                    val now = SystemClock.uptimeMillis()
                    if (lastTickMs < 0L) {
                        lastTickMs = now
                    } else {
                        val dt = (now - lastTickMs).coerceIn(0L, MAX_PACED_FRAME_STEP_MS)
                        lastTickMs = now
                        pacedElapsedMs += dt
                    }
                    (pacedElapsedMs.toFloat() / totalDuration.toFloat()).coerceIn(0f, 1f)
                } else {
                    (anim.animatedValue as Float).coerceIn(0f, 1f)
                }
                val eased = curve.getInterpolation(rawFraction)
                carouselOffset = startOffset + (end - startOffset) * eased
                invalidateCarousel()
                if (useClampedPacing && pacedElapsedMs >= totalDuration) {
                    reset()
                }
            }
            doOnEnd {
                if (motion === this) {
                    reset()
                }
            }
        }
        motion = animator
        // For button-triggered turns (start == 0), start on the next Choreographer frame so
        // synchronous layout/navigation work finishes before frame 0 renders.
        if (useClampedPacing && startOffset == 0f) {
            val startTask = Runnable {
                pendingMotionStart = null
                if (motion === animator && isAttachedToWindow) {
                    animator.start()
                }
            }
            pendingMotionStart = startTask
            invalidateCarousel()
            postOnAnimation(startTask)
        } else {
            animator.start()
        }
    }

    private companion object {
        const val MAX_PACED_FRAME_STEP_MS = 20L
    }

    private fun stopMotion() {
        pendingMotionStart?.let { removeCallbacks(it) }
        pendingMotionStart = null
        motion?.removeAllUpdateListeners()
        motion?.removeAllListeners()
        motion?.cancel()
        motion = null
    }

    private fun reset(revealDetails: Boolean = true) {
        removeCallbacks(release)
        stopMotion()
        val wasMoving = coverMoving
        carouselOffset = 0f
        carouselTurnStep = 0
        oldCover = null
        dragCover = null
        oldDrawable = null
        incomingFallback = null
        keepPreviewForTurn = false
        adjacentCover = null
        carouselPreviewStep = 0
        carouselPreviewStationId = null
        if (revealDetails) {
            coverMoving = false
            syncDetailsVisibility()
            if (wasMoving && !panelMoving) {
                onMotionFinished?.invoke()
            }
        }
        invalidateCarousel()
    }

    override fun onDetachedFromWindow() {
        carouselExpectedStep = 0
        panelMoving = false
        reset()
        super.onDetachedFromWindow()
    }
}
