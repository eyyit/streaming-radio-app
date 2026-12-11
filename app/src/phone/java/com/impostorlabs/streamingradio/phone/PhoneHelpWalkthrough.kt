package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme

/** Coordinates persistence and replay state for the 2-step phone onboarding walkthrough. */
internal object PhoneHelpWalkthrough {
    private const val PREFS = "phone_help_walkthrough"
    private const val KEY_COMPLETED = "completed"
    private const val KEY_REPLAY_PENDING = "replay_pending"
    private const val LEGACY_GESTURE_PREFS = "phone_player_gesture_guide"
    private const val LEGACY_CAST_TIP_PREFS = "phone_cast_intro_tip"

    fun isCompleted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_COMPLETED, false)

    fun markCompleted(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COMPLETED, true)
            .putBoolean(KEY_REPLAY_PENDING, false)
            .apply()
        // Keep legacy one-time tips aligned so users are not prompted twice after finishing the tour.
        context.getSharedPreferences(LEGACY_GESTURE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("dismissed", true)
            .apply()
        context.getSharedPreferences(LEGACY_CAST_TIP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("shown", true)
            .apply()
    }

    fun requestReplay(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REPLAY_PENDING, true)
            .apply()
    }

    fun hasPendingReplay(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_REPLAY_PENDING, false)

    fun consumeReplayRequest(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_REPLAY_PENDING, false)) return false
        prefs.edit().putBoolean(KEY_REPLAY_PENDING, false).apply()
        return true
    }
}

/**
 * Two-step Apple-style interactive spotlight walkthrough over the live Phone Library:
 * - Step 1: Spotlights Settings (Playlists) and Cast (Speakers) + explains core controls.
 * - Step 2: Spotlights cover art gestures (swipe left/right for stations, up/down for player/library).
 */
internal class PhoneHelpWalkthroughOverlay(
    context: Context,
    private val settingsAnchor: View?,
    private val castAnchor: View?,
    private val artworkAnchor: View?,
    private val onFinished: () -> Unit
) : FrameLayout(context) {

    private val theme = AppearanceTheme.current(context)
    private val accent = theme.accent
    private val overlayWindowPos = IntArray(2)
    private val targetWindowPos = IntArray(2)
    private val settingsBounds = RectF()
    private val castBounds = RectF()
    private val artworkBounds = RectF()
    private val scrimPath = Path()
    private val arrowPath = Path()
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var step = 0
    private val cardBody: LinearLayout
    private val step1Content: LinearLayout
    private val step2Content: LinearLayout
    private val stepBadge: TextView
    private val cardScroll: ScrollView

    init {
        tag = "phone_help_walkthrough_overlay"
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        ViewCompat.setAccessibilityPaneTitle(this, context.getString(R.string.phone_walkthrough_step1_title))

        cardBody = PhoneUi.column(context).apply {
            setPadding(dp(22), dp(20), dp(22), dp(20))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        stepBadge = TextView(context).apply {
            tag = "phone_walkthrough_step_badge"
            textSize = 12f
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = GradientDrawable().apply {
                setColor(withAlpha(accent, 0x1c))
                setStroke(dp(1), accent)
                cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        cardBody.addView(stepBadge, LinearLayout.LayoutParams(-2, -2))
        cardBody.addView(PhoneUi.gap(context, 12))

        step1Content = buildStep1()
        step2Content = buildStep2().apply { visibility = View.GONE }
        cardBody.addView(step1Content, LinearLayout.LayoutParams(-1, -2))
        cardBody.addView(step2Content, LinearLayout.LayoutParams(-1, -2))

        cardScroll = ScrollView(context).apply {
            background = borderedCard(CARD_SURFACE, CARD_BORDER, 24)
            clipToOutline = true
            elevation = dp(12).toFloat()
            isFillViewport = false
            addView(cardBody, LayoutParams(-1, -2))
        }
        addView(cardScroll)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            requestLayout()
            insets
        }
        bindStep(0, animateCard = false)
    }

    fun startEntranceAnimation() {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            alpha = 1f
            return
        }
        alpha = 0f
        animate()
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(APPLE_EASE_OUT)
            .start()
    }

    private fun buildStep1(): LinearLayout = PhoneUi.column(context).apply {
        addView(PhoneUi.text(context, context.getString(R.string.phone_walkthrough_step1_title), 20f).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        })
        addView(PhoneUi.gap(context, 16))
        addView(iconFeatureRow(R.drawable.ic_control_list, context.getString(R.string.phone_walkthrough_step1_playlists)))
        addView(PhoneUi.gap(context, 12))
        addView(iconFeatureRow(R.drawable.phone_cast, context.getString(R.string.phone_walkthrough_step1_cast)))
        addView(PhoneUi.gap(context, 12))
        addView(iconFeatureRow(R.drawable.phone_ic_view_expand, context.getString(R.string.phone_walkthrough_step1_artwork)))
        addView(PhoneUi.gap(context, 20))

        val actions = PhoneUi.row(context)
        val skipBtn = Button(context).apply {
            tag = "phone_walkthrough_skip_btn"
            text = context.getString(R.string.phone_walkthrough_skip)
            textSize = 15f
            isAllCaps = false
            includeFontPadding = false
            setTextColor(MUTED_TEXT)
            minHeight = dp(48)
            minimumHeight = dp(48)
            backgroundTintList = null
            background = rippleSurface(PhoneUi.shape(context, Color.TRANSPARENT, 24))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { onFinished() }
        }
        val nextBtn = Button(context).apply {
            tag = "phone_walkthrough_next_btn"
            text = context.getString(R.string.phone_walkthrough_next)
            textSize = 15f
            isAllCaps = false
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.onAccent)
            minHeight = dp(48)
            minimumHeight = dp(48)
            backgroundTintList = null
            background = rippleSurface(PhoneUi.shape(context, accent, 24))
            setPadding(dp(24), dp(8), dp(24), dp(8))
            setOnClickListener { bindStep(1, animateCard = true) }
        }
        actions.addView(skipBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        actions.addView(nextBtn, LinearLayout.LayoutParams(0, -2, 1.25f))
        addView(actions)
    }

    private fun buildStep2(): LinearLayout = PhoneUi.column(context).apply {
        addView(PhoneUi.text(context, context.getString(R.string.phone_walkthrough_step2_title), 20f).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        })
        addView(PhoneUi.gap(context, 16))
        addView(gestureKeyRow("← / →", context.getString(R.string.phone_walkthrough_step2_horizontal)))
        addView(PhoneUi.gap(context, 10))
        addView(gestureKeyRow("↑ / ↓", context.getString(R.string.phone_walkthrough_step2_vertical)))
        addView(PhoneUi.gap(context, 14))
        addView(PhoneUi.text(context, context.getString(R.string.phone_walkthrough_replay_hint), 12.5f, muted = true).apply {
            gravity = Gravity.CENTER
            setTextColor(MUTED_TEXT)
        })
        addView(PhoneUi.gap(context, 16))
        val doneBtn = Button(context).apply {
            tag = "phone_walkthrough_done_btn"
            text = context.getString(R.string.phone_walkthrough_start_listening)
            textSize = 15.5f
            isAllCaps = false
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.onAccent)
            minHeight = dp(50)
            minimumHeight = dp(50)
            backgroundTintList = null
            background = rippleSurface(PhoneUi.shape(context, accent, 25))
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { onFinished() }
        }
        addView(doneBtn, LinearLayout.LayoutParams(-1, -2))
    }

    private fun iconFeatureRow(iconRes: Int, copy: String): LinearLayout = PhoneUi.row(context).apply {
        val badge = FrameLayout(context).apply {
            background = PhoneUi.shape(context, BADGE_SURFACE, 10)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(accent)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        badge.addView(icon, LayoutParams(dp(20), dp(20), Gravity.CENTER))
        addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
        addView(
            PhoneUi.text(context, copy, 14f).apply {
                setLineSpacing(0f, 1.2f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
    }

    private fun gestureKeyRow(symbol: String, copy: String): LinearLayout = PhoneUi.row(context).apply {
        val badge = PhoneUi.text(context, symbol, 14.5f).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(accent)
            background = PhoneUi.shape(context, BADGE_SURFACE, 10)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(badge, LinearLayout.LayoutParams(dp(60), -2).apply { marginEnd = dp(12) })
        addView(
            PhoneUi.text(context, copy, 14f).apply {
                setLineSpacing(0f, 1.2f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
    }

    private fun bindStep(newStep: Int, animateCard: Boolean) {
        step = newStep
        stepBadge.text = context.getString(R.string.phone_walkthrough_step_format, newStep + 1, 2)
        step1Content.visibility = if (newStep == 0) View.VISIBLE else View.GONE
        step2Content.visibility = if (newStep == 1) View.VISIBLE else View.GONE
        ViewCompat.setAccessibilityPaneTitle(
            this,
            context.getString(
                if (newStep == 0) R.string.phone_walkthrough_step1_title
                else R.string.phone_walkthrough_step2_title
            )
        )
        if (animateCard && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            cardScroll.alpha = 0.25f
            cardScroll.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(APPLE_EASE_OUT)
                .start()
        } else {
            cardScroll.alpha = 1f
        }
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val cardW = (w - dp(40)).coerceIn(0, dp(368))
        val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val maxCardH = (h - (insets?.top ?: 0) - (insets?.bottom ?: 0) - dp(48)).coerceAtLeast(0)
        cardScroll.measure(
            MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxCardH, MeasureSpec.AT_MOST)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        getLocationInWindow(overlayWindowPos)
        captureBounds(settingsAnchor, settingsBounds, dp(6).toFloat())
        captureBounds(castAnchor, castBounds, dp(4).toFloat())
        captureBounds(artworkAnchor, artworkBounds, dp(4).toFloat())

        val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val minTop = (insets?.top ?: 0) + dp(16)
        val maxTop = (height - (insets?.bottom ?: 0) - dp(16) - cardScroll.measuredHeight).coerceAtLeast(minTop)

        val desiredTop = if (step == 1 && !artworkBounds.isEmpty) {
            (artworkBounds.bottom.toInt() + dp(20)).coerceIn(minTop, maxTop)
        } else {
            val safeCenter = minTop + ((maxTop - minTop) / 2)
            // Keep Step 1 card cleanly clear of the bottom Settings spotlight when possible.
            val aboveSettings = if (!settingsBounds.isEmpty) {
                (settingsBounds.top.toInt() - dp(16) - cardScroll.measuredHeight).coerceAtLeast(minTop)
            } else safeCenter
            minOf(safeCenter, aboveSettings).coerceIn(minTop, maxTop)
        }
        val cardLeft = (width - cardScroll.measuredWidth) / 2
        cardScroll.layout(
            cardLeft,
            desiredTop,
            cardLeft + cardScroll.measuredWidth,
            desiredTop + cardScroll.measuredHeight
        )
    }

    private fun captureBounds(view: View?, out: RectF, pad: Float) {
        if (view == null || !view.isShown || view.width <= 0 || view.height <= 0) {
            out.setEmpty()
            return
        }
        view.getLocationInWindow(targetWindowPos)
        val l = (targetWindowPos[0] - overlayWindowPos[0]).toFloat() - pad
        val t = (targetWindowPos[1] - overlayWindowPos[1]).toFloat() - pad
        out.set(l, t, l + view.width + pad * 2f, t + view.height + pad * 2f)
    }

    override fun onDraw(canvas: Canvas) {
        scrimPath.rewind()
        scrimPath.fillType = Path.FillType.EVEN_ODD
        scrimPath.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)

        if (step == 0) {
            if (!castBounds.isEmpty) addCircleCutout(scrimPath, castBounds)
            if (!settingsBounds.isEmpty) {
                val pill = settingsPillBounds(settingsBounds)
                val r = dp(18).toFloat()
                scrimPath.addRoundRect(pill, r, r, Path.Direction.CW)
            }
        } else if (!artworkBounds.isEmpty) {
            val r = dp(18).toFloat()
            scrimPath.addRoundRect(artworkBounds, r, r, Path.Direction.CW)
        }

        scrimPaint.color = SCRIM_COLOR
        canvas.drawPath(scrimPath, scrimPaint)

        if (step == 0) {
            if (!castBounds.isEmpty) drawCircleSpotlight(canvas, castBounds)
            if (!settingsBounds.isEmpty) {
                drawRoundedSpotlight(canvas, settingsPillBounds(settingsBounds), dp(18).toFloat())
            }
        } else if (!artworkBounds.isEmpty) {
            drawRoundedSpotlight(canvas, artworkBounds, dp(18).toFloat())
            drawGestureHintArrows(canvas, artworkBounds)
        }
    }

    private fun settingsPillBounds(bounds: RectF): RectF {
        val w = minOf(bounds.width(), dp(104).toFloat()).coerceAtLeast(dp(76).toFloat())
        val h = minOf(bounds.height(), dp(68).toFloat()).coerceAtLeast(dp(52).toFloat())
        val cx = bounds.centerX().coerceIn(w / 2f + dp(8), (width - w / 2f - dp(8)).coerceAtLeast(w / 2f))
        val cy = bounds.centerY()
        return RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    }

    private fun addCircleCutout(path: Path, bounds: RectF) {
        val radius = (maxOf(bounds.width(), bounds.height()) / 2f).coerceAtLeast(dp(22).toFloat())
        path.addCircle(bounds.centerX(), bounds.centerY(), radius, Path.Direction.CW)
    }

    private fun drawCircleSpotlight(canvas: Canvas, bounds: RectF) {
        val radius = (maxOf(bounds.width(), bounds.height()) / 2f).coerceAtLeast(dp(22).toFloat())
        ringGlowPaint.color = withAlpha(accent, 0x44)
        ringGlowPaint.strokeWidth = dp(7).toFloat()
        canvas.drawCircle(bounds.centerX(), bounds.centerY(), radius + dp(2), ringGlowPaint)

        ringPaint.color = accent
        ringPaint.strokeWidth = dp(2).toFloat()
        canvas.drawCircle(bounds.centerX(), bounds.centerY(), radius, ringPaint)
    }

    private fun drawRoundedSpotlight(canvas: Canvas, bounds: RectF, radius: Float) {
        ringGlowPaint.color = withAlpha(accent, 0x3A)
        ringGlowPaint.strokeWidth = dp(7).toFloat()
        canvas.drawRoundRect(bounds, radius, radius, ringGlowPaint)

        ringPaint.color = accent
        ringPaint.strokeWidth = dp(2).toFloat()
        canvas.drawRoundRect(bounds, radius, radius, ringPaint)
    }

    private fun drawGestureHintArrows(canvas: Canvas, bounds: RectF) {
        val size = minOf(bounds.width(), bounds.height())
        if (size < dp(48)) return
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val start = size * 0.14f
        val end = size * 0.36f
        val head = size * 0.08f
        arrowPaint.strokeWidth = dp(3).toFloat()
        drawDirectionArrow(canvas, cx, cy, -1f, 0f, start, end, head, accent)
        drawDirectionArrow(canvas, cx, cy, 1f, 0f, start, end, head, accent)
        drawDirectionArrow(canvas, cx, cy, 0f, -1f, start, end, head, PhoneUi.TEXT)
        drawDirectionArrow(canvas, cx, cy, 0f, 1f, start, end, head, PhoneUi.TEXT)
    }

    private fun drawDirectionArrow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        dx: Float,
        dy: Float,
        start: Float,
        end: Float,
        head: Float,
        color: Int
    ) {
        arrowPath.rewind()
        arrowPath.moveTo(cx + dx * start, cy + dy * start)
        arrowPath.lineTo(cx + dx * end, cy + dy * end)
        val backX = cx + dx * (end - head)
        val backY = cy + dy * (end - head)
        arrowPath.moveTo(backX - dy * head * 0.7f, backY + dx * head * 0.7f)
        arrowPath.lineTo(cx + dx * end, cy + dy * end)
        arrowPath.lineTo(backX + dy * head * 0.7f, backY - dx * head * 0.7f)
        arrowPaint.color = color
        canvas.drawPath(arrowPath, arrowPaint)
    }

    private fun borderedCard(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun rippleSurface(content: GradientDrawable) =
        RippleDrawable(ColorStateList.valueOf(0x28FFFFFF), content, null)

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    private fun dp(value: Int) = PhoneUi.dp(context, value)

    private companion object {
        const val SCRIM_COLOR = 0xBD07090D.toInt()
        const val CARD_SURFACE = 0xFF1C1F24.toInt()
        const val CARD_BORDER = 0xFF2E343E.toInt()
        const val BADGE_SURFACE = 0xFF252A32.toInt()
        const val MUTED_TEXT = 0xFF9AA3B2.toInt()
        val APPLE_EASE_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    }
}
