package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.playback.LivePlaybackHub

/** Expanded phone player using the shared playback dock. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhonePlayerActivity : PhonePlaybackActivity() {
    companion object {
        const val CENTER_ACTIVE_STATION = "center_active_station_on_entry"
    }

    override val showMiniPlayer = false

    private lateinit var playerArtwork: PhoneCarouselArtwork
    private lateinit var playerTitleText: TextView
    private lateinit var playerArtistText: TextView
    private lateinit var playerStationText: TextView
    private lateinit var playerCollectionText: TextView
    private lateinit var trackActionChipsRow: LinearLayout
    private lateinit var copyChip: View
    private lateinit var ytMusicChip: View
    private lateinit var spotifyChip: View
    private lateinit var playerScrollPanel: ScrollView
    private var currentDisplayedStationTitle: String? = null

    private val gestureGuidePreferences by lazy {
        getSharedPreferences("phone_player_gesture_guide", Context.MODE_PRIVATE)
    }
    private var playerGestureGuide: PhonePlayerGestureGuide? = null
    private var playerGuideBackCallback: OnBackPressedCallback? = null
    private var playerGuideBackground: View? = null
    private var playerGuideBackgroundFocusability: Int? = null
    private var hasGuideStation = false
    private var stationAreaMoving = false
    private val showGuide = Runnable { showGestureGuide() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PhoneLibraryActivity.usesLandscapeSplit(resources.configuration)) {
            val libraryIntent = Intent(this, PhoneLibraryActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(CENTER_ACTIVE_STATION, true)
            }
            startActivity(libraryIntent)
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                revealStationList()
            }
        })
    }

    override fun onStationAreaMotion(moving: Boolean) {
        stationAreaMoving = moving
        if (::playerArtwork.isInitialized) {
            playerArtwork.setPanelMoving(moving)
        }
        if (!moving) {
            scheduleGestureGuide()
        }
    }

    private fun revealStationList(enteringFromTop: Boolean = false, centerActive: Boolean = false) {
        val libraryDestination = PhoneLibraryActivity::class.java
        PhoneWheelTransition.prepare(
            playerScrollPanel,
            libraryDestination.name,
            enteringFromTop,
            fadeOutgoing = true,
            sharedViews = playerTransitionViews
        )
        val libraryIntent = Intent(this, libraryDestination).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (centerActive) {
                putExtra(CENTER_ACTIVE_STATION, true)
            }
        }
        startActivity(libraryIntent)
        finish()
        overridePendingTransition(0, 0)
    }

    override fun buildBody(): View = PhoneUi.column(this).apply {
        addView(buildPlayerHeader { revealStationList() })

        val playerViewport = object : ScrollView(this@PhonePlayerActivity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (::playerCollectionText.isInitialized &&
                    View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED
                ) {
                    val availableTextWidth =
                        (View.MeasureSpec.getSize(widthMeasureSpec) - dp(24)).coerceAtLeast(0)
                    // Keep the label allocation stable when metadata changes visibility.
                    val reservedDetailsHeight = playerDetailViews().sumOf { label ->
                        val fontMetrics = label.paint.fontMetricsInt
                        val initialLineHeight = if (label.includeFontPadding) {
                            fontMetrics.bottom - fontMetrics.top
                        } else {
                            fontMetrics.descent - fontMetrics.ascent
                        }
                        initialLineHeight + (label.maxLines - 1) * label.lineHeight +
                            label.compoundPaddingTop + label.compoundPaddingBottom
                    }
                    val availableArtworkHeight =
                        View.MeasureSpec.getSize(heightMeasureSpec) - dp(32) -
                            reservedDetailsHeight - dp(56) - playbackStatusHeight()
                    playerArtwork.layoutParams.width = minOf(
                        (availableTextWidth - dp(16)).coerceAtLeast(0),
                        availableArtworkHeight.coerceAtLeast(dp(72))
                    )
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            isFillViewport = true
        }
        playerScrollPanel = playerViewport
        animateStationArea(playerViewport)

        val playerContent = PhoneUi.column(this@PhonePlayerActivity).apply {
            setPadding(dp(12), dp(16), dp(12), dp(16))
        }
        playerArtwork = PhoneCarouselArtwork(this@PhonePlayerActivity, square = true).apply {
            useExpandedViewport(playerViewport)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 16)
            clipToOutline = true
            contentDescription = "Current track artwork or station image"
        }
        enableArtworkStationSwipe(
            playerArtwork,
            onVerticalSwipe = { revealStationList(enteringFromTop = it > 0f) }
        )
        playerContent.addView(playerArtwork, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        })

        playerTitleText = PhoneUi.text(this@PhonePlayerActivity, size = 34f).apply {
            setPadding(0, dp(24), 0, 0)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        playerArtistText = PhoneUi.text(this@PhonePlayerActivity, size = 22f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        playerStationText = PhoneUi.text(this@PhonePlayerActivity, size = 18f, muted = true).apply {
            setPadding(0, dp(20), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        playerCollectionText = PhoneUi.text(this@PhonePlayerActivity, size = 16f, muted = true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            PhoneUi.applyTabularNumbers(this)
        }
        playerDetailViews().forEach { label ->
            label.setOnClickListener { revealStationList(centerActive = true) }
            playerContent.addView(label)
        }
        attachTrackLongPressCopy(
            playerTitleText,
            playerArtistText,
            titleProvider = { playerTitleText.text },
            artistProvider = { playerArtistText.text }
        )
        copyChip = createTrackActionChip(
            tag = "phone_track_chip_copy",
            label = "Copy",
            contentDescription = "Copy track and artist",
            iconDrawable = TrackChipIconDrawable(TrackChipIconKind.COPY, dp(15))
        ) {
            copyTrackMetadataToClipboard(
                playerTitleText.text,
                playerArtistText.text,
                currentDisplayedStationTitle
            )
        }
        ytMusicChip = createTrackActionChip(
            tag = "phone_track_chip_yt_music",
            label = "YT Music",
            contentDescription = "Search in YouTube Music",
            iconDrawable = TrackChipIconDrawable(TrackChipIconKind.YOUTUBE_MUSIC, dp(16))
        ) {
            openTrackSearchInYouTubeMusic(
                playerTitleText.text,
                playerArtistText.text,
                currentDisplayedStationTitle
            )
        }
        spotifyChip = createTrackActionChip(
            tag = "phone_track_chip_spotify",
            label = "Spotify",
            contentDescription = "Search in Spotify",
            iconDrawable = TrackChipIconDrawable(TrackChipIconKind.SPOTIFY, dp(16))
        ) {
            openTrackSearchInSpotify(
                playerTitleText.text,
                playerArtistText.text,
                currentDisplayedStationTitle
            )
        }
        trackActionChipsRow = LinearLayout(this@PhonePlayerActivity).apply {
            tag = "phone_track_action_chips"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
            visibility = View.INVISIBLE
            addView(copyChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(ytMusicChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(spotifyChip, LinearLayout.LayoutParams(-2, -2))
        }
        val chipsScroll = android.widget.HorizontalScrollView(this@PhonePlayerActivity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(trackActionChipsRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        }
        playerContent.addView(
            chipsScroll,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        )
        playerArtwork.attachDetails(
            playerTitleText,
            playerArtistText,
            playerStationText,
            playerCollectionText
        )
        playerTransitionViews = listOf(
            playerArtwork,
            playerTitleText,
            playerArtistText,
            playerStationText
        )
        playerViewport.addView(playerContent)
        addView(playerViewport, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun playerDetailViews(): List<TextView> = listOf(
        playerTitleText,
        playerArtistText,
        playerStationText,
        playerCollectionText
    )

    private fun presentPlayerQuality(output: String, quality: String?): String {
        val visibleDetails = listOfNotNull(output, quality).filter { it.isNotBlank() }
        return visibleDetails.joinToString(" · ")
    }

    override fun renderContent() {
        val playbackSnapshot = LivePlaybackHub.snapshot()
        if (!::playerArtwork.isInitialized) return

        val castRouting = PhoneCastRouting.get(applicationContext)
        val receiverSnapshot = castRouting.displaySnapshot()
        val displayedStation = if (receiverSnapshot != null) {
            receiverSnapshot.stationId?.let(repo::findById)
        } else {
            shownStation()
        }
        val receiverMetadata = activeCastMetadata(displayedStation?.channelId)
        val trackDescription = trackText(displayedStation?.channelId)
        val receiverMatchesPlayback = receiverSnapshot?.stationId != null &&
            receiverSnapshot.stationId == playbackSnapshot.activeChannelId
        val canShowTrackMetadata = receiverSnapshot == null ||
            receiverMetadata?.announcement != null || receiverMatchesPlayback
        val displayedArtist = trackDescription.detail.takeIf { canShowTrackMetadata }.orEmpty()

        val displayedQuality = if (receiverSnapshot == null) {
            playbackSnapshot.audioSpecs?.technicalDetail()
        } else {
            castRouting.activeCastQuality(displayedStation?.channelId)
                ?: playbackSnapshot.audioSpecs?.technicalDetail()
                    .takeIf { receiverMatchesPlayback }
        }
        val displayedOutput = receiverSnapshot?.let { "Casting to ${it.receiverName}" }
            ?: collectionLabel()

        loadArt(
            playerArtwork,
            displayedStation,
            canShowTrackMetadata,
            displayedStation?.title ?: receiverSnapshot?.title
        )

        val displayedTitle = if (receiverSnapshot != null && !canShowTrackMetadata) {
            receiverSnapshot.title ?: displayedStation?.title ?: "Casting"
        } else {
            trackDescription.headline.ifBlank {
                displayedStation?.title ?: receiverSnapshot?.title ?: "Add a playlist to start"
            }
        }
        val displayedStationName = displayedStation?.title ?: receiverSnapshot?.title
        currentDisplayedStationTitle = displayedStationName
        val displayedStationLabel = displayedStationName?.let { "Station: $it" }.orEmpty()
        val displayedCollection = presentPlayerQuality(displayedOutput, displayedQuality)
        val hasSearchableTrack = formatTrackSearchQuery(
            displayedTitle,
            displayedArtist,
            displayedStationName
        ) != null

        hasGuideStation = displayedStation != null || !receiverSnapshot?.title.isNullOrBlank()
        scheduleGestureGuide()
        playerArtwork.displayDetails {
            playerTitleText.text = displayedTitle
            playerArtistText.text = displayedArtist
            playerArtistText.visibility = if (displayedArtist.isBlank()) View.GONE else View.VISIBLE
            playerStationText.text = displayedStationLabel
            playerCollectionText.text = displayedCollection

            val stationAvailable = displayedStation != null || receiverSnapshot?.title != null
            playerDetailViews().forEach { label ->
                label.isClickable = stationAvailable
                label.isFocusable = stationAvailable
            }
            trackActionChipsRow.visibility = if (hasSearchableTrack) View.VISIBLE else View.INVISIBLE
            listOf(copyChip, ytMusicChip, spotifyChip).forEach { chip ->
                chip.isEnabled = hasSearchableTrack
                chip.isClickable = hasSearchableTrack
                chip.isFocusable = hasSearchableTrack
            }
        }
    }

    private fun createTrackActionChip(
        tag: String,
        label: String,
        contentDescription: String,
        iconDrawable: Drawable,
        onClick: () -> Unit
    ): View {
        val pillBg = PhoneUi.rippleSurface(
            this,
            PhoneUi.SURFACE,
            radius = 999,
            strokeColor = PhoneUi.BORDER,
            strokeWidthDp = 1
        )
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            isDuplicateParentStateEnabled = true
            setPadding(dp(11), dp(7), dp(12), dp(7))
            minimumHeight = dp(36)
            val icon = ImageView(this@PhonePlayerActivity).apply {
                setImageDrawable(iconDrawable)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val text = PhoneUi.text(this@PhonePlayerActivity, label, 13f).apply {
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(icon, LinearLayout.LayoutParams(iconDrawable.intrinsicWidth, iconDrawable.intrinsicHeight).apply {
                marginEnd = dp(6)
            })
            addView(text, LinearLayout.LayoutParams(-2, -2))
        }
        return FrameLayout(this).apply {
            this.tag = tag
            this.contentDescription = contentDescription
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
            addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            setOnClickListener { onClick() }
        }
    }

    private enum class TrackChipIconKind { COPY, YOUTUBE_MUSIC, SPOTIFY }

    private class TrackChipIconDrawable(
        private val kind: TrackChipIconKind,
        private val sizePx: Int
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val rect = RectF()

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = minOf(w, h) / 2f

            when (kind) {
                TrackChipIconKind.COPY -> {
                    paint.style = Paint.Style.STROKE
                    paint.color = PhoneUi.TEXT
                    paint.strokeWidth = maxOf(1.4f, r * 0.2f)
                    val sw = w * 0.52f
                    val sh = h * 0.62f
                    val rad = r * 0.22f
                    rect.set(b.left + w * 0.14f, b.top + h * 0.12f, b.left + w * 0.14f + sw, b.top + h * 0.12f + sh)
                    canvas.drawRoundRect(rect, rad, rad, paint)
                    paint.style = Paint.Style.FILL
                    paint.color = PhoneUi.SURFACE
                    rect.set(b.left + w * 0.34f, b.top + h * 0.26f, b.left + w * 0.34f + sw, b.top + h * 0.26f + sh)
                    canvas.drawRoundRect(rect, rad, rad, paint)
                    paint.style = Paint.Style.STROKE
                    paint.color = PhoneUi.TEXT
                    canvas.drawRoundRect(rect, rad, rad, paint)
                }
                TrackChipIconKind.YOUTUBE_MUSIC -> {
                    paint.style = Paint.Style.FILL
                    paint.color = 0xffff0000.toInt()
                    canvas.drawCircle(cx, cy, r, paint)
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.WHITE
                    paint.strokeWidth = maxOf(1f, r * 0.11f)
                    canvas.drawCircle(cx, cy, r * 0.62f, paint)
                    paint.style = Paint.Style.FILL
                    path.reset()
                    path.moveTo(cx - r * 0.18f, cy - r * 0.30f)
                    path.lineTo(cx + r * 0.34f, cy)
                    path.lineTo(cx - r * 0.18f, cy + r * 0.30f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                TrackChipIconKind.SPOTIFY -> {
                    paint.style = Paint.Style.FILL
                    paint.color = 0xff1db954.toInt()
                    canvas.drawCircle(cx, cy, r, paint)
                    paint.style = Paint.Style.STROKE
                    paint.color = 0xff0d0e12.toInt()
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.strokeWidth = maxOf(1.2f, r * 0.17f)
                    for (i in 0..2) {
                        val yOff = (-0.24f + i * 0.26f) * r
                        val halfSpan = (0.52f - i * 0.08f) * r
                        val arch = (0.16f - i * 0.02f) * r
                        path.reset()
                        path.moveTo(cx - halfSpan, cy + yOff + arch * 0.4f)
                        path.quadTo(cx, cy + yOff - arch, cx + halfSpan, cy + yOff + arch * 0.55f)
                        canvas.drawPath(path, paint)
                    }
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Android Drawable")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    override fun onPause() {
        if (::playerArtwork.isInitialized) playerArtwork.removeCallbacks(showGuide)
        dismissGestureGuide()
        super.onPause()
    }

    private fun scheduleGestureGuide() {
        if (!hasGuideStation || playerGestureGuide != null ||
            gestureGuidePreferences.getBoolean("dismissed", false)
        ) return

        playerArtwork.removeCallbacks(showGuide)
        playerArtwork.postOnAnimation(showGuide)
    }

    private fun showGestureGuide() {
        if (!hasGuideStation || isFinishing || stationAreaMoving || playerGestureGuide != null ||
            gestureGuidePreferences.getBoolean("dismissed", false) ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) return

        if (!playerArtwork.isLaidOut || playerArtwork.width == 0) {
            scheduleGestureGuide()
            return
        }

        val playerRoot = findViewById<FrameLayout>(android.R.id.content)
        val playerSurface = playerRoot.getChildAt(0)
        val guideOverlay = PhonePlayerGestureGuide(this, playerArtwork) {
            acknowledgeGestureGuide()
        }
        playerGuideBackground = playerSurface
        playerSurface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        (playerSurface as? android.view.ViewGroup)?.let { surfaceGroup ->
            playerGuideBackgroundFocusability = surfaceGroup.descendantFocusability
            surfaceGroup.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        playerGestureGuide = guideOverlay
        playerRoot.addView(guideOverlay, FrameLayout.LayoutParams(-1, -1))
        guideOverlay.post { guideOverlay.requestFocus() }
        playerGuideBackCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                acknowledgeGestureGuide()
            }
        }.also {
            onBackPressedDispatcher.addCallback(this, it)
        }
    }

    private fun acknowledgeGestureGuide() {
        gestureGuidePreferences.edit().putBoolean("dismissed", true).apply()
        dismissGestureGuide()
    }

    override fun onDestroy() {
        if (::playerArtwork.isInitialized) playerArtwork.removeCallbacks(showGuide)
        dismissGestureGuide()
        super.onDestroy()
    }

    private fun dismissGestureGuide() {
        playerGuideBackCallback?.remove()
        playerGuideBackCallback = null
        playerGestureGuide?.let { overlay ->
            (overlay.parent as? FrameLayout)?.removeView(overlay)
        }
        playerGestureGuide = null
        playerGuideBackground?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        (playerGuideBackground as? android.view.ViewGroup)?.let { surfaceGroup ->
            playerGuideBackgroundFocusability?.let { surfaceGroup.descendantFocusability = it }
        }
        playerGuideBackgroundFocusability = null
        playerGuideBackground = null
    }
}
