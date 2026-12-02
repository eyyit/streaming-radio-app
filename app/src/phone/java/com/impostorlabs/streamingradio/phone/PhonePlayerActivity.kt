package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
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
    private lateinit var playerScrollPanel: ScrollView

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
                            reservedDetailsHeight - playbackStatusHeight()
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
        }
        playerDetailViews().forEach { label ->
            label.setOnClickListener { revealStationList(centerActive = true) }
            playerContent.addView(label)
        }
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
        val displayedStationLabel = (displayedStation?.title ?: receiverSnapshot?.title)
            ?.let { "Station: $it" }.orEmpty()
        val displayedCollection = presentPlayerQuality(displayedOutput, displayedQuality)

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
        }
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
