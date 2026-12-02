package com.impostorlabs.streamingradio.phone

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
import kotlin.math.cos
import kotlin.math.sin

/** Composites captured panes and artwork through the wheel's projected faces. */
internal object PhoneWheelTransition {
    private const val DURATION_MS = 310L
    private const val MAX_BITMAP_PIXELS = 600_000L
    private const val EXPIRY_MS = 2_000L

    private data class Pending(
        val destination: String,
        val bitmap: Bitmap?,
        val sourceBounds: RectF?,
        val enteringFromTop: Boolean,
        val fadeOutgoing: Boolean,
        val shared: List<Snapshot?>,
        val browseControls: Snapshot?,
        val createdAt: Long,
    )

    private data class Snapshot(val image: Bitmap, val bounds: RectF)

    private var queuedTransition: Pending? = null

    /** Keeps outgoing artwork separate from the bounded pane capture. */
    fun prepare(
        source: View?, destination: String, enteringFromTop: Boolean,
        fadeOutgoing: Boolean = false, sharedViews: List<View> = emptyList(),
        browseControls: View? = null,
    ) {
        val departingPane = source?.takeIf { it.width > 0 && it.height > 0 }
        val departingArtwork = sharedViews.map(::snapshot)
        val departingImage = departingPane?.let { paneView ->
            withoutSharedViews(sharedViews) { capture(paneView) }
        }
        queuedTransition = Pending(
            destination,
            departingImage,
            departingPane?.let(::screenBounds),
            enteringFromTop,
            fadeOutgoing,
            departingArtwork,
            browseControls?.let(::snapshot),
            SystemClock.uptimeMillis(),
        )
    }

    /** Waits for destination layout before presenting the captured transition. */
    fun playIncoming(
        activity: ComponentActivity,
        livePanel: View,
        sharedViews: List<View>,
        browseControls: View?,
        onMoving: (Boolean) -> Unit = {},
        ready: () -> Boolean = { true },
    ) {
        val scheduledTransition = queuedTransition ?: return
        queuedTransition = null
        if (SystemClock.uptimeMillis() - scheduledTransition.createdAt > EXPIRY_MS ||
            scheduledTransition.destination != activity.javaClass.name
        ) return

        val transitionHost = activity.window.decorView as? ViewGroup ?: return
        livePanel.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!activity.isFinishing && !ready()) return false
                livePanel.viewTreeObserver.removeOnPreDrawListener(this)
                if (!activity.isFinishing && livePanel.width > 0 && livePanel.height > 0) {
                    animate(
                        activity,
                        transitionHost,
                        livePanel,
                        scheduledTransition,
                        sharedViews,
                        browseControls,
                        onMoving,
                    )
                }
                return true
            }
        })
    }

    private fun screenBounds(view: View): RectF {
        val captureOrigin = IntArray(2)
        view.getLocationOnScreen(captureOrigin)
        val captureLeft = captureOrigin[0].toFloat()
        val captureTop = captureOrigin[1].toFloat()
        return RectF(
            captureLeft,
            captureTop,
            captureLeft + view.width,
            captureTop + view.height,
        )
    }

    private fun snapshot(view: View): Snapshot? =
        if (view.isShown && view.alpha > 0f && view.width > 0 && view.height > 0) {
            capture(view)?.let { capturedImage -> Snapshot(capturedImage, screenBounds(view)) }
        } else {
            null
        }

    private inline fun <T> withoutSharedViews(views: List<View>, draw: () -> T): T {
        val captureAlphas = views.map { it.alpha }
        views.forEach { it.alpha = 0f }
        return try {
            draw()
        } finally {
            views.zip(captureAlphas).forEach { (capturedView, savedAlpha) ->
                capturedView.alpha = savedAlpha
            }
        }
    }

    private fun capture(view: View): Bitmap? = runCatching {
        val captureScale = minOf(
            1f,
            kotlin.math.sqrt(MAX_BITMAP_PIXELS.toFloat() / (view.width.toLong() * view.height)),
        )
        val captureWidth = (view.width * captureScale).toInt().coerceAtLeast(1)
        val captureHeight = (view.height * captureScale).toInt().coerceAtLeast(1)
        Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888).also { paneImage ->
            Canvas(paneImage).apply {
                scale(captureWidth.toFloat() / view.width, captureHeight.toFloat() / view.height)
                view.draw(this)
            }
        }
    }.getOrNull()

    private fun animate(
        activity: ComponentActivity,
        root: ViewGroup,
        livePanel: View,
        pending: Pending,
        sharedViews: List<View>,
        browseControls: View?,
        onMoving: (Boolean) -> Unit,
    ) {
        val departingImage = pending.bitmap ?: return
        if (!ValueAnimator.areAnimatorsEnabled()) return

        val arrivingScreenOrigin = IntArray(2)
        val overlayScreenOrigin = IntArray(2)
        livePanel.getLocationOnScreen(arrivingScreenOrigin)
        root.getLocationOnScreen(overlayScreenOrigin)
        val arrivingLeft = (arrivingScreenOrigin[0] - overlayScreenOrigin[0]).toFloat()
        val arrivingTop = (arrivingScreenOrigin[1] - overlayScreenOrigin[1]).toFloat()
        val arrivingWidth = livePanel.width.toFloat()
        val arrivingHeight = livePanel.height.toFloat()
        val departingScreenBounds = pending.sourceBounds ?: return
        val departingLeft = departingScreenBounds.left - overlayScreenOrigin[0]
        val departingTop = departingScreenBounds.top - overlayScreenOrigin[1]
        val departingWidth = departingScreenBounds.width()
        val departingHeight = departingScreenBounds.height()
        val wheelDirection = if (pending.enteringFromTop) -1f else 1f
        val savedPanelAlpha = livePanel.alpha

        val arrivingArtwork = if (pending.shared.any { it != null }) {
            sharedViews.map(::snapshot)
        } else {
            emptyList()
        }
        val artworkPairs = pending.shared.zip(arrivingArtwork).mapIndexedNotNull {
                artworkIndex, (departingCapture, arrivingCapture) ->
            if (departingCapture != null && arrivingCapture != null) {
                Triple(sharedViews[artworkIndex], departingCapture, arrivingCapture)
            } else {
                null
            }
        }
        val savedArtworkAlphas = artworkPairs.map { (artworkView, _, _) ->
            artworkView to artworkView.alpha
        }
        val arrivingControls = browseControls?.let(::snapshot)
        val savedControlsAlpha = browseControls?.alpha
        val transitionControls = arrivingControls ?: pending.browseControls
        val controlsSlideDistance = PhoneUi.dp(activity, 12).toFloat()
        val listSlideDistance = PhoneUi.dp(activity, 26).toFloat()

        onMoving(true)
        val arrivingImage = withoutSharedViews(savedArtworkAlphas.map { it.first }) {
            capture(livePanel)
        } ?: run {
            onMoving(false)
            return
        }

        val transitionSurface = object : View(activity) {
            val wheelBounds = RectF()
            val faceImageBounds = RectF(0f, 0f, arrivingWidth, arrivingHeight)
            val unprojectedCorners = floatArrayOf(
                0f, 0f,
                arrivingWidth, 0f,
                arrivingWidth, arrivingHeight,
                0f, arrivingHeight,
            )
            val projectedCorners = FloatArray(8)
            val wheelProjection = Matrix()
            val transitionPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            val departingPaneBounds = RectF(
                departingLeft,
                departingTop,
                departingLeft + departingWidth,
                departingTop + departingHeight,
            )
            val arrivingPaneBounds = RectF(
                arrivingLeft,
                arrivingTop,
                arrivingLeft + arrivingWidth,
                arrivingTop + arrivingHeight,
            )
            val artworkFrameBounds = RectF()
            val slideFrameBounds = RectF()
            var wheelProgress = 0f
            var timelineProgress = 0f

            override fun onDraw(canvas: Canvas) {
                val rotationProgress = wheelProgress
                val rotationAngle = rotationProgress * (Math.PI.toFloat() / 2f)
                val geometryProgress = if (pending.fadeOutgoing) 1f else rotationProgress
                val frameLeft = departingLeft + (arrivingLeft - departingLeft) * geometryProgress
                val frameTop = departingTop + (arrivingTop - departingTop) * geometryProgress
                val frameWidth = departingWidth +
                    (arrivingWidth - departingWidth) * geometryProgress
                val frameHeight = departingHeight +
                    (arrivingHeight - departingHeight) * geometryProgress
                wheelBounds.set(
                    frameLeft,
                    frameTop,
                    frameLeft + frameWidth,
                    frameTop + frameHeight,
                )
                val departingFaceHeight = frameHeight * cos(rotationAngle).coerceAtLeast(0f)
                val arrivingFaceHeight = frameHeight * sin(rotationAngle).coerceAtLeast(0f)
                val wheelSeam = frameHeight / 2f +
                    wheelDirection * frameHeight / 2f * (1f - 2f * rotationProgress)

                if (pending.fadeOutgoing && timelineProgress < 0.5f) {
                    transitionPaint.alpha = ((1f - timelineProgress * 2f) * 255).toInt()
                    canvas.drawBitmap(departingImage, null, departingPaneBounds, transitionPaint)
                    transitionPaint.alpha = 255
                }

                if (transitionControls != null) {
                    val browseProgress = if (arrivingControls != null) {
                        timelineProgress
                    } else {
                        1f - timelineProgress
                    }
                    val controlsReveal = reveal(browseProgress, 0.24f, 0.87f)
                    val listReveal = reveal(browseProgress, 0.34f, 0.97f)
                    val browsePaneImage = if (arrivingControls != null) {
                        arrivingImage
                    } else {
                        departingImage
                    }
                    val browsePaneBounds = if (arrivingControls != null) {
                        arrivingPaneBounds
                    } else {
                        departingPaneBounds
                    }
                    val controlsSlide = controlsSlideDistance * (1f - controlsReveal)
                    val browseClipState = canvas.save()
                    canvas.clipRect(
                        browsePaneBounds.left,
                        browsePaneBounds.top + controlsSlide,
                        browsePaneBounds.right,
                        browsePaneBounds.bottom,
                    )
                    slideFrameBounds.set(browsePaneBounds)
                    slideFrameBounds.offset(0f, listSlideDistance * (1f - listReveal))
                    transitionPaint.alpha = (255 * listReveal).toInt()
                    canvas.drawBitmap(browsePaneImage, null, slideFrameBounds, transitionPaint)
                    canvas.restoreToCount(browseClipState)

                    slideFrameBounds.set(transitionControls.bounds)
                    slideFrameBounds.offset(
                        -overlayScreenOrigin[0].toFloat(),
                        -overlayScreenOrigin[1] + controlsSlide,
                    )
                    transitionPaint.alpha = (255 * controlsReveal).toInt()
                    canvas.drawBitmap(
                        transitionControls.image,
                        null,
                        slideFrameBounds,
                        transitionPaint,
                    )
                    transitionPaint.alpha = 255
                } else {
                    val wheelClipState = canvas.save()
                    canvas.clipRect(wheelBounds)
                    val departingFaceAbove = wheelDirection > 0f
                    if (!pending.fadeOutgoing) {
                        drawFace(
                            canvas,
                            wheelSeam,
                            departingFaceHeight,
                            departingFaceAbove,
                            rotationProgress,
                        ) {
                            canvas.drawBitmap(departingImage, null, faceImageBounds, transitionPaint)
                        }
                    }
                    drawFace(
                        canvas,
                        wheelSeam,
                        arrivingFaceHeight,
                        !departingFaceAbove,
                        1f - rotationProgress,
                    ) {
                        canvas.drawBitmap(arrivingImage, null, faceImageBounds, transitionPaint)
                    }
                    canvas.restoreToCount(wheelClipState)
                }

                for ((artworkView, departingCapture, arrivingCapture) in artworkPairs) {
                    val departingArtworkBounds = departingCapture.bounds
                    val arrivingArtworkBounds = arrivingCapture.bounds
                    artworkFrameBounds.set(
                        departingArtworkBounds.left +
                            (arrivingArtworkBounds.left - departingArtworkBounds.left) *
                            rotationProgress - overlayScreenOrigin[0],
                        departingArtworkBounds.top +
                            (arrivingArtworkBounds.top - departingArtworkBounds.top) *
                            rotationProgress - overlayScreenOrigin[1],
                        departingArtworkBounds.right +
                            (arrivingArtworkBounds.right - departingArtworkBounds.right) *
                            rotationProgress - overlayScreenOrigin[0],
                        departingArtworkBounds.bottom +
                            (arrivingArtworkBounds.bottom - departingArtworkBounds.bottom) *
                            rotationProgress - overlayScreenOrigin[1],
                    )
                    transitionPaint.alpha = if (artworkView is PhoneCarouselArtwork) {
                        255
                    } else {
                        (255 * (1f - rotationProgress)).toInt()
                    }
                    canvas.drawBitmap(
                        departingCapture.image,
                        null,
                        artworkFrameBounds,
                        transitionPaint,
                    )
                    transitionPaint.alpha = (255 * rotationProgress).toInt()
                    canvas.drawBitmap(
                        arrivingCapture.image,
                        null,
                        artworkFrameBounds,
                        transitionPaint,
                    )
                    transitionPaint.alpha = 255
                }
            }

            private fun reveal(progress: Float, start: Float, end: Float): Float {
                val revealFraction = ((progress - start) / (end - start)).coerceIn(0f, 1f)
                return revealFraction * revealFraction * (3f - 2f * revealFraction)
            }

            private inline fun drawFace(
                canvas: Canvas,
                seam: Float,
                faceHeight: Float,
                above: Boolean,
                depth: Float,
                draw: () -> Unit,
            ) {
                if (faceHeight < 1f) return
                val recedingEdgeInset = wheelBounds.width() * 0.11f * depth
                val upperEdgeInset = if (above) recedingEdgeInset else 0f
                val lowerEdgeInset = if (above) 0f else recedingEdgeInset
                val projectedTop = wheelBounds.top + if (above) seam - faceHeight else seam
                val projectedBottom = projectedTop + faceHeight
                projectedCorners[0] = wheelBounds.left + upperEdgeInset
                projectedCorners[1] = projectedTop
                projectedCorners[2] = wheelBounds.right - upperEdgeInset
                projectedCorners[3] = projectedTop
                projectedCorners[4] = wheelBounds.right - lowerEdgeInset
                projectedCorners[5] = projectedBottom
                projectedCorners[6] = wheelBounds.left + lowerEdgeInset
                projectedCorners[7] = projectedBottom
                wheelProjection.setPolyToPoly(unprojectedCorners, 0, projectedCorners, 0, 4)
                val faceProjectionState = canvas.save()
                canvas.concat(wheelProjection)
                draw()
                canvas.restoreToCount(faceProjectionState)
            }
        }.apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            layout(0, 0, root.width, root.height)
        }

        livePanel.alpha = 0f
        if (arrivingControls != null) browseControls?.alpha = 0f
        // Artwork loading can change alpha; visibility keeps its live destination
        // hidden while the captured images travel to the destination bounds.
        savedArtworkAlphas.forEach { (artworkView, _) ->
            if (artworkView is PhoneCarouselArtwork) {
                artworkView.visibility = View.INVISIBLE
            } else {
                artworkView.alpha = 0f
            }
        }
        root.overlay.add(transitionSurface)

        var transitionRestored = false
        val restoreTransitionViews = {
            if (!transitionRestored) {
                transitionRestored = true
                root.overlay.remove(transitionSurface)
                livePanel.alpha = savedPanelAlpha
                if (savedControlsAlpha != null) browseControls?.alpha = savedControlsAlpha
                savedArtworkAlphas.forEach { (artworkView, savedAlpha) ->
                    if (artworkView is PhoneCarouselArtwork) {
                        artworkView.visibility = View.VISIBLE
                    } else {
                        artworkView.alpha = savedAlpha
                    }
                }
                onMoving(false)
            }
        }

        val wheelAnimator = ValueAnimator.ofFloat(0f, 1f).setDuration(DURATION_MS)
        val wheelEasing = PathInterpolator(0.22f, 0f, 0.12f, 1f)
        wheelAnimator.interpolator = LinearInterpolator()
        wheelAnimator.addUpdateListener { animationFrame ->
            transitionSurface.timelineProgress = animationFrame.animatedFraction
            transitionSurface.wheelProgress =
                wheelEasing.getInterpolation(transitionSurface.timelineProgress)
            transitionSurface.invalidate()
        }

        val transitionOwner = WeakReference(activity)
        val transitionLifecycle = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                wheelAnimator.cancel()
                restoreTransitionViews()
                owner.lifecycle.removeObserver(this)
            }
        }
        activity.lifecycle.addObserver(transitionLifecycle)
        wheelAnimator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                restoreTransitionViews()
                transitionOwner.get()?.lifecycle?.removeObserver(transitionLifecycle)
            }

            override fun onAnimationCancel(animation: Animator) = restoreTransitionViews()
        })
        wheelAnimator.start()
    }
}
