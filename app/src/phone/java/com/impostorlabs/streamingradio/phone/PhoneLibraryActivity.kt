package com.impostorlabs.streamingradio.phone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.streamingradio.R as LibraryResources
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(UnstableApi::class)
class PhoneLibraryActivity : PhonePlaybackActivity() {
    companion object {
        internal fun usesLandscapeSplit(config: Configuration): Boolean =
            config.orientation == Configuration.ORIENTATION_LANDSCAPE && config.screenWidthDp >= 560
    }

    override val showMiniPlayer = false

    private val libraryUsesSplit get() = usesLandscapeSplit(resources.configuration)
    private var libraryBrowseId = "all"
    private var collectionPickerOpen = false
    private var pendingLibraryPosition: Parcelable? = null
    private val libraryPositions = mutableMapOf<String, Parcelable?>()

    private lateinit var libraryUtilities: View
    private var libraryPortraitSummary: View? = null
    private lateinit var libraryControlsContainer: LinearLayout
    private lateinit var libraryEmptyWelcomeContainer: ScrollView
    private lateinit var libraryArtwork: PhoneCarouselArtwork
    private lateinit var libraryTrackTitle: TextView
    private lateinit var libraryTrackArtist: TextView
    private lateinit var libraryStationTitle: TextView
    private var libraryQualityLabel: TextView? = null
    private lateinit var libraryCollectionLabel: TextView
    private lateinit var libraryCollectionSelector: View
    private lateinit var libraryBrowseHeading: View
    private lateinit var libraryBrowseTabs: LinearLayout
    private lateinit var libraryCollectionPicker: LinearLayout
    private lateinit var libraryStationArea: LinearLayout
    private lateinit var libraryStationList: RecyclerView
    private lateinit var libraryEmptyLabel: TextView
    private lateinit var libraryStationAdapter: PhoneStationAdapter

    private val libraryStationFollow = PhoneStationFollow()
    private var libraryPickerRevision = ""
    private var libraryArtworkReady = false
    private var libraryArtworkPreparing = false
    private var deferredFollowCenter = false
    private var deferredFollowStationId: String? = null
    private var deferredPostMotionWork = false
    private var notificationPermissionPending = false
    private var helpWalkthroughPending = false
    private var helpWalkthroughOverlay: PhoneHelpWalkthroughOverlay? = null
    private val libraryNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            notificationPermissionPending = false
            scheduleHelpWalkthrough()
        }
    private val libraryPickerBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            showChooser(false)
        }
    }
    private val helpWalkthroughBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            removeHelpWalkthrough(persist = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        libraryBrowseId =
            savedInstanceState?.getString("browse")?.takeIf { it == "favorites" } ?: "all"
        collectionPickerOpen = savedInstanceState?.getBoolean("picking") ?: false
        pendingLibraryPosition = savedInstanceState?.getParcelable("list_position")

        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, libraryPickerBack)
        onBackPressedDispatcher.addCallback(this, helpWalkthroughBack)
        libraryPickerBack.isEnabled = collectionPickerOpen

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionPending = true
            libraryNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        scheduleHelpWalkthrough()
    }

    override fun onPause() {
        removeHelpWalkthrough(persist = false)
        super.onPause()
    }

    override fun onStop() {
        libraryStationFollow.reset()
        super.onStop()
    }

    override fun stationAreaReady() =
        libraryArtworkReady && !libraryStationFollow.isCentering

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeLibraryIntent(intent)
    }

    private fun consumeLibraryIntent(intent: Intent) {
        setIntent(intent)
        showChooser(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("browse", libraryBrowseId)
        outState.putBoolean("picking", collectionPickerOpen)
        outState.putParcelable(
            "list_position",
            libraryStationList.layoutManager?.onSaveInstanceState()
        )
        super.onSaveInstanceState(outState)
    }

    override fun buildBody(): View {
        if (!libraryUsesSplit) return buildLibraryPane()

        return PhoneUi.column(this).apply {
            libraryUtilities = buildPlayerHeader(split = true)
            addView(libraryUtilities)
            addView(PhoneUi.divider(this@PhoneLibraryActivity))

            val libraryPanes = PhoneUi.row(this@PhoneLibraryActivity).apply {
                gravity = Gravity.TOP
                setPadding(0, dp(8), 0, 0)
                addView(buildLibraryPane(), LinearLayout.LayoutParams(0, -1, 55f))
                addView(
                    View(this@PhoneLibraryActivity).apply {
                        setBackgroundColor(PhoneUi.CONTROL)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(1), -1).apply {
                        marginStart = dp(12)
                        marginEnd = dp(12)
                    }
                )
                addView(buildLandscapePlayer(), LinearLayout.LayoutParams(0, -1, 45f))
            }
            addView(libraryPanes, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }

    private fun buildLibraryPane(): View = LibraryBody(this).apply {
        if (!libraryUsesSplit) {
            libraryUtilities = buildPlayerHeader()
            headerContent.addView(libraryUtilities)
            val portraitSummary = buildPortraitSummary()
            libraryPortraitSummary = portraitSummary
            headerContent.addView(
                portraitSummary,
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(12)
                }
            )
        }

        val collectionSelector = PhoneUi.row(this@PhoneLibraryActivity).apply {
            minimumHeight = dp(48)
            background = PhoneUi.rippleSurface(context, PhoneUi.CONTROL, 12)
            setPadding(dp(12), 0, dp(8), 0)
            isClickable = true
            isFocusable = true
            contentDescription = "Choose playback collection"
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                    info.contentDescription =
                        "Choose playback collection. Playing from: ${collectionLabel()}. Play mode: ${prefs.playMode.label}."
                    info.stateDescription = if (collectionPickerOpen) "Expanded" else "Collapsed"
                    info.addAction(
                        if (collectionPickerOpen) AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_COLLAPSE
                        else AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_EXPAND
                    )
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    return when (action) {
                        AccessibilityNodeInfoCompat.ACTION_EXPAND -> {
                            showChooser(true)
                            true
                        }
                        AccessibilityNodeInfoCompat.ACTION_COLLAPSE -> {
                            showChooser(false)
                            true
                        }
                        else -> super.performAccessibilityAction(host, action, args)
                    }
                }
            })
            setOnClickListener { showChooser(!collectionPickerOpen) }
        }
        libraryCollectionSelector = collectionSelector
        libraryCollectionLabel = PhoneUi.text(this@PhoneLibraryActivity)
        collectionSelector.addView(
            libraryCollectionLabel,
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        collectionSelector.addView(
            PhoneUi.icon(
                this@PhoneLibraryActivity,
                LibraryResources.drawable.ic_expand_more,
                ""
            ).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isFocusable = false
                setOnClickListener { showChooser(!collectionPickerOpen) }
            }
        )

        val libraryControls = PhoneUi.column(this@PhoneLibraryActivity)
        libraryControlsContainer = libraryControls
        libraryControls.addView(collectionSelector)
        if (!libraryUsesSplit) {
            libraryControls.addView(PhoneUi.gap(this@PhoneLibraryActivity, 12))
        }
        libraryBrowseHeading =
            PhoneUi.text(this@PhoneLibraryActivity, "Browse library", 14f, true)
        if (!libraryUsesSplit) libraryControls.addView(libraryBrowseHeading)

        libraryBrowseTabs = PhoneUi.row(this@PhoneLibraryActivity)
        listOf("all" to "All stations", "favorites" to "Favorites").forEach { (id, caption) ->
            val browseButton = PhoneUi.button(this@PhoneLibraryActivity, caption) {
                changeBrowse(id)
            }.apply {
                tag = id
                textSize = 14f
                setPadding(dp(4), 0, dp(4), 0)
            }
            libraryBrowseTabs.addView(browseButton, LinearLayout.LayoutParams(0, -2, 1f))
        }
        libraryControls.addView(libraryBrowseTabs)
        headerContent.addView(libraryControls)

        libraryStationArea = PhoneUi.column(this@PhoneLibraryActivity)
        libraryEmptyLabel = PhoneUi.text(this@PhoneLibraryActivity, size = 16f, muted = true)
        libraryStationArea.addView(libraryEmptyLabel)
        libraryStationList = RecyclerView(this@PhoneLibraryActivity).apply {
            layoutManager = LinearLayoutManager(context)
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
            clipToPadding = false
            setPadding(0, 0, 0, playbackStatusHeight() + dp(8))
            visibility = View.VISIBLE
        }
        libraryStationAdapter = PhoneStationAdapter(
            this@PhoneLibraryActivity,
            prefs,
            repo,
            compact = libraryUsesSplit
        ) { selected ->
            val playbackRoute = if (libraryBrowseId == "favorites") {
                StreamingRadioService.ROUTE_STARRED
            } else {
                StreamingRadioService.ROUTE_CATALOG
            }
            playStation(selected, playbackRoute)
        }
        libraryStationList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0 || recyclerView.adapter !== libraryStationAdapter) return
                val stationLayout = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val firstRow = stationLayout.findFirstVisibleItemPosition()
                val lastRow = stationLayout.findLastVisibleItemPosition()
                if (dy > 0) {
                    libraryStationAdapter.prefetchAhead(lastRow + 1, lastRow + 32)
                } else {
                    libraryStationAdapter.prefetchAhead(
                        firstRow - 32,
                        firstRow - 1,
                        backwards = true
                    )
                }
            }
        })
        libraryStationArea.addView(
            libraryStationList,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )
        if (!libraryUsesSplit) animateStationArea(libraryStationArea, libraryControls)
        addView(libraryStationArea, LinearLayout.LayoutParams(-1, 0, 1f))

        libraryEmptyWelcomeContainer = buildEmptyWelcomeCard().apply {
            visibility = View.GONE
        }
        addView(libraryEmptyWelcomeContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        libraryCollectionPicker = PhoneUi.column(this@PhoneLibraryActivity)
        val collectionScroll = ScrollView(this@PhoneLibraryActivity).apply {
            addView(libraryCollectionPicker)
            tag = "phone_collection_chooser"
        }
        addView(collectionScroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun buildEmptyWelcomeCard(): ScrollView {
        val theme = AppearanceTheme.current(this)
        val accent = theme.accent
        val outer = PhoneUi.column(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(12), dp(4), dp(16))
        }
        val card = PhoneUi.column(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(0xFF1C1F24.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0xFF2E343E.toInt())
            }
            setPadding(dp(24), dp(28), dp(24), dp(22))
        }

        val badgeHalo = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((accent and 0x00FFFFFF) or 0x20000000)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val badgeCore = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((accent and 0x00FFFFFF) or 0x33000000)
                setStroke(dp(1), (accent and 0x00FFFFFF) or 0x66000000)
            }
        }
        val badgeIcon = ImageView(this).apply {
            setImageResource(LibraryResources.drawable.ic_radio)
            imageTintList = ColorStateList.valueOf(accent)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        badgeCore.addView(badgeIcon, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        badgeHalo.addView(badgeCore, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER))
        card.addView(badgeHalo, LinearLayout.LayoutParams(dp(76), dp(76)))

        card.addView(PhoneUi.gap(this, 18))
        card.addView(
            PhoneUi.text(this, getString(LibraryResources.string.phone_empty_welcome_title), 22f).apply {
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
            }
        )
        card.addView(PhoneUi.gap(this, 10))
        card.addView(
            PhoneUi.text(
                this,
                getString(LibraryResources.string.phone_empty_welcome_body),
                14.5f,
                muted = true
            ).apply {
                gravity = Gravity.CENTER
                setTextColor(0xFF9AA3B2.toInt())
                setLineSpacing(0f, 1.25f)
            }
        )
        card.addView(PhoneUi.gap(this, 24))

        val browseButton = Button(this).apply {
            tag = "phone_empty_browse_directory_btn"
            text = getString(LibraryResources.string.phone_empty_browse_directory)
            textSize = 16f
            isAllCaps = false
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.onAccent)
            minHeight = dp(52)
            minimumHeight = dp(52)
            backgroundTintList = null
            background = RippleDrawable(
                ColorStateList.valueOf(0x28FFFFFF),
                PhoneUi.shape(this@PhoneLibraryActivity, accent, 26),
                null
            )
            setPadding(dp(28), dp(12), dp(28), dp(12))
            setOnClickListener {
                startActivity(Intent(this@PhoneLibraryActivity, PhoneDirectoryActivity::class.java))
            }
        }
        card.addView(browseButton, LinearLayout.LayoutParams(-1, -2))

        card.addView(PhoneUi.gap(this, 10))
        val addButton = Button(this).apply {
            tag = "phone_empty_add_playlist_btn"
            text = getString(LibraryResources.string.phone_empty_add_playlist)
            textSize = 16f
            isAllCaps = false
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            minHeight = dp(52)
            minimumHeight = dp(52)
            backgroundTintList = null
            background = RippleDrawable(
                ColorStateList.valueOf(0x28FFFFFF),
                PhoneUi.shape(this@PhoneLibraryActivity, PhoneUi.CONTROL, 26),
                null
            )
            setPadding(dp(28), dp(12), dp(28), dp(12))
            setOnClickListener {
                startActivity(Intent(this@PhoneLibraryActivity, PhoneImportActivity::class.java))
            }
        }
        card.addView(addButton, LinearLayout.LayoutParams(-1, -2))

        card.addView(PhoneUi.gap(this, 8))
        val manageButton = Button(this).apply {
            tag = "phone_empty_manage_settings_btn"
            text = getString(LibraryResources.string.phone_empty_manage_settings)
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            setTextColor(accent)
            minHeight = dp(48)
            minimumHeight = dp(48)
            backgroundTintList = null
            background = RippleDrawable(
                ColorStateList.valueOf(0x20FFFFFF),
                PhoneUi.shape(this@PhoneLibraryActivity, Color.TRANSPARENT, 24),
                null
            )
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener {
                startActivity(Intent(this@PhoneLibraryActivity, PhonePlaylistCatalogActivity::class.java))
            }
        }
        card.addView(manageButton, LinearLayout.LayoutParams(-2, -2))

        outer.addView(card, LinearLayout.LayoutParams(-1, -2))
        return ScrollView(this).apply {
            tag = "phone_library_empty_welcome"
            isFillViewport = true
            addView(outer)
        }
    }

    private fun scheduleHelpWalkthrough() {
        if (helpWalkthroughPending || helpWalkthroughOverlay != null) return
        if (notificationPermissionPending || isFinishing || isDestroyed) return
        val replayPending = PhoneHelpWalkthrough.hasPendingReplay(this)
        if (!replayPending && (repo.all().isEmpty() || PhoneHelpWalkthrough.isCompleted(this))) return
        helpWalkthroughPending = true
        window.decorView.postOnAnimation {
            helpWalkthroughPending = false
            showHelpWalkthroughIfEligible()
        }
    }

    private fun showHelpWalkthroughIfEligible() {
        if (helpWalkthroughOverlay != null || notificationPermissionPending || isFinishing || isDestroyed) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val isReplay = PhoneHelpWalkthrough.hasPendingReplay(this)
        if (!isReplay && (repo.all().isEmpty() || PhoneHelpWalkthrough.isCompleted(this))) return
        if (isReplay) PhoneHelpWalkthrough.consumeReplayRequest(this)
        if (collectionPickerOpen) showChooser(false)

        val host = findViewById<ViewGroup>(android.R.id.content) ?: return
        val overlay = PhoneHelpWalkthroughOverlay(
            context = this,
            settingsAnchor = settingsActionView,
            castAnchor = castButtonView,
            artworkAnchor = if (::libraryArtwork.isInitialized && libraryArtwork.isShown) libraryArtwork else null,
            onFinished = { removeHelpWalkthrough(persist = true) }
        )
        helpWalkthroughOverlay = overlay
        helpWalkthroughBack.isEnabled = true
        host.getChildAt(0)?.let { behind ->
            behind.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            (behind as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        host.addView(overlay, ViewGroup.LayoutParams(-1, -1))
        overlay.requestFocus()
        overlay.startEntranceAnimation()
    }

    private fun removeHelpWalkthrough(persist: Boolean) {
        helpWalkthroughPending = false
        val overlay = helpWalkthroughOverlay ?: return
        helpWalkthroughOverlay = null
        helpWalkthroughBack.isEnabled = false
        val host = overlay.parent as? ViewGroup
        host?.removeView(overlay)
        host?.getChildAt(0)?.let { behind ->
            behind.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            (behind as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (persist) PhoneHelpWalkthrough.markCompleted(this)
    }

    private fun buildPortraitSummary(): View {
        val librarySummary = PhoneUi.row(this@PhoneLibraryActivity).apply {
            minimumHeight = dp(120)
            isClickable = true
            isFocusable = true
            background = PhoneUi.rippleSurface(context, PhoneUi.CANVAS, 12)
            setOnClickListener { openLibrarySummary() }
        }
        libraryArtwork = PhoneCarouselArtwork(this@PhoneLibraryActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 12)
            clipToOutline = true
            contentDescription = "Current track artwork or station image"
            onMotionFinished = { flushDeferredPostMotionWork() }
        }
        enableArtworkStationSwipe(libraryArtwork, expandOnTap = true)
        libraryArtwork.setOnClickListener { openLibrarySummary() }
        librarySummary.addView(
            libraryArtwork,
            LinearLayout.LayoutParams(dp(118), dp(118)).apply {
                marginStart = dp(6)
                marginEnd = dp(22)
            }
        )

        val summaryLabels = PhoneUi.column(this@PhoneLibraryActivity)
        libraryTrackTitle = PhoneUi.text(this@PhoneLibraryActivity, size = 22f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        libraryTrackArtist = PhoneUi.text(this@PhoneLibraryActivity, size = 18f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        libraryStationTitle =
            PhoneUi.text(this@PhoneLibraryActivity, size = 16f, muted = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        listOf(libraryTrackTitle, libraryTrackArtist, libraryStationTitle).forEach {
            summaryLabels.addView(it)
        }
        listOf(libraryTrackTitle, libraryTrackArtist).forEach {
            it.setOnClickListener { openLibrarySummary() }
        }
        attachTrackLongPressCopy(
            libraryTrackTitle,
            libraryTrackArtist,
            titleProvider = { libraryTrackTitle.text },
            artistProvider = { libraryTrackArtist.text }
        )
        libraryArtwork.attachDetails(
            libraryTrackTitle,
            libraryTrackArtist,
            libraryStationTitle
        )
        playerTransitionViews = listOf(
            libraryArtwork,
            libraryTrackTitle,
            libraryTrackArtist,
            libraryStationTitle
        )
        librarySummary.addView(summaryLabels, LinearLayout.LayoutParams(0, -2, 1f))
        return librarySummary
    }

    private fun openLibrarySummary() {
        if (repo.all().isEmpty()) {
            startActivity(Intent(this, PhoneImportActivity::class.java))
        } else {
            openExpandedPlayer()
        }
    }

    private fun buildLandscapePlayer(): View = PhoneUi.column(this).apply {
        splitTransportHost = this
        val playerDetails = PhoneUi.column(this@PhoneLibraryActivity).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        libraryArtwork = PhoneCarouselArtwork(this@PhoneLibraryActivity, square = true).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 16)
            clipToOutline = true
            contentDescription = "Current track artwork or station image"
            onMotionFinished = { flushDeferredPostMotionWork() }
        }
        enableArtworkStationSwipe(libraryArtwork)
        playerDetails.addView(libraryArtwork, LinearLayout.LayoutParams(dp(160), -2))

        fun label(size: Float, muted: Boolean = false) =
            PhoneUi.text(this@PhoneLibraryActivity, size = size, muted = muted).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }

        libraryTrackTitle = label(24f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, 0)
        }
        libraryTrackArtist = label(16f)
        libraryStationTitle = label(14f, muted = true)
        val qualityLabel = label(12f, muted = true).also {
            PhoneUi.applyTabularNumbers(it)
            libraryQualityLabel = it
        }
        val playerLabels = listOf(
            libraryTrackTitle,
            libraryTrackArtist,
            libraryStationTitle,
            qualityLabel
        )
        playerLabels.forEach(playerDetails::addView)
        attachTrackLongPressCopy(
            libraryTrackTitle,
            libraryTrackArtist,
            titleProvider = { libraryTrackTitle.text },
            artistProvider = { libraryTrackArtist.text }
        )
        libraryArtwork.attachDetails(*playerLabels.toTypedArray())

        val playerScroll = object : ScrollView(this@PhoneLibraryActivity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val labelHeight = playerLabels.sumOf { labelView ->
                    val fontBounds = labelView.paint.fontMetricsInt
                    fontBounds.descent - fontBounds.ascent +
                        labelView.paddingTop + labelView.paddingBottom
                }
                val artworkRoom = MeasureSpec.getSize(heightMeasureSpec) - labelHeight - dp(8)
                libraryArtwork.layoutParams.width = minOf(
                    MeasureSpec.getSize(widthMeasureSpec),
                    artworkRoom.coerceIn(dp(56), dp(248))
                )
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            isFillViewport = true
            addView(playerDetails)
        }
        addView(playerScroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun changeBrowse(id: String) {
        if (libraryBrowseId == id) return
        libraryPositions[libraryBrowseId] =
            libraryStationList.layoutManager?.onSaveInstanceState()
        libraryBrowseId = id
        pendingLibraryPosition = libraryPositions[id]
        renderContent()
    }

    private fun showChooser(value: Boolean) {
        collectionPickerOpen = value
        libraryPickerBack.isEnabled = value
        renderContent()
    }

    override fun renderContent() {
        val playbackSnapshot = LivePlaybackHub.snapshot()
        if (!::libraryStationList.isInitialized) return

        val castSnapshot = PhoneCastRouting.get(applicationContext).displaySnapshot()
        val displayedStation = if (castSnapshot == null) {
            shownStation()
        } else {
            castSnapshot.stationId?.let(repo::findById)
        }
        val trackLabels = trackText()
        val libraryTheme = AppearanceTheme.current(this)
        val metadataApplies = castSnapshot == null ||
            (castSnapshot.stationId != null &&
                castSnapshot.stationId == playbackSnapshot.activeChannelId)
        val artistCaption = trackLabels.detail.takeIf { metadataApplies }.orEmpty()

        loadArt(
            libraryArtwork,
            displayedStation,
            metadataApplies,
            displayedStation?.title ?: castSnapshot?.title
        )
        val trackCaption = if (castSnapshot != null && !metadataApplies) {
            castSnapshot.title ?: displayedStation?.title ?: "Casting"
        } else {
            trackLabels.headline.ifBlank {
                displayedStation?.title ?: castSnapshot?.title ?: "Add a playlist to start"
            }
        }
        val stationCaption = (displayedStation?.title ?: castSnapshot?.title).orEmpty()
        libraryArtwork.displayDetails {
            libraryTrackTitle.text = trackCaption
            libraryTrackArtist.text = artistCaption
            libraryTrackArtist.visibility =
                if (artistCaption.isBlank()) View.GONE else View.VISIBLE
            libraryStationTitle.text =
                if (libraryUsesSplit && trackCaption == stationCaption) "" else stationCaption
            if (libraryUsesSplit) {
                libraryStationTitle.visibility =
                    if (libraryStationTitle.text.isEmpty()) View.GONE else View.VISIBLE
            }
            libraryQualityLabel?.apply {
                text = playbackSnapshot.audioSpecs?.technicalDetail()
                    .takeIf { metadataApplies }.orEmpty()
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
        }

        val collectionRoute =
            prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
        val playModeCaption = when (prefs.playMode) {
            QueuePlayMode.MOST_LISTENED -> {
                if (collectionRoute == StreamingRadioService.ROUTE_CATALOG ||
                    collectionRoute == StreamingRadioService.ROUTE_STARRED
                ) {
                    " · Most listened"
                } else {
                    ""
                }
            }
            QueuePlayMode.SHUFFLE -> " · Shuffle"
            QueuePlayMode.SAVED_ORDER -> ""
        }
        libraryCollectionLabel.text = "Playing from: ${collectionLabel()}$playModeCaption"
        ViewCompat.setStateDescription(
            libraryCollectionSelector,
            "${libraryCollectionLabel.text}. Play mode: ${prefs.playMode.label}. " +
                if (collectionPickerOpen) "Expanded" else "Collapsed"
        )

        val needsCentering =
            intent.getBooleanExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION, false)
        val playbackStationId =
            if (castSnapshot == null) playbackSnapshot.activeChannelId else castSnapshot.stationId
        if (needsCentering && playbackStationId != null && libraryBrowseId == "favorites" &&
            repo.starred().none { it.channelId == playbackStationId }
        ) {
            libraryBrowseId = "all"
        }

        val emptyLibrary = repo.all().isEmpty() && castSnapshot == null
        if (emptyLibrary && collectionPickerOpen) {
            collectionPickerOpen = false
            libraryPickerBack.isEnabled = false
        }
        setEmptyLibraryHeaderMode(emptyLibrary)
        libraryPortraitSummary?.visibility = if (emptyLibrary) View.GONE else View.VISIBLE
        libraryControlsContainer.visibility = if (emptyLibrary) View.GONE else View.VISIBLE
        libraryEmptyWelcomeContainer.visibility = if (emptyLibrary) View.VISIBLE else View.GONE

        val browseVisibility = if (emptyLibrary || collectionPickerOpen) View.GONE else View.VISIBLE
        libraryUtilities.visibility =
            if (!emptyLibrary && collectionPickerOpen && !libraryUsesSplit) View.GONE else View.VISIBLE
        libraryStationArea.visibility = browseVisibility
        libraryBrowseTabs.visibility = browseVisibility
        libraryBrowseHeading.visibility = browseVisibility
        (libraryCollectionPicker.parent as View).visibility =
            if (!emptyLibrary && collectionPickerOpen) View.VISIBLE else View.GONE

        for (tabIndex in 0 until libraryBrowseTabs.childCount) {
            (libraryBrowseTabs.getChildAt(tabIndex) as Button).apply {
                val activeTab = tag == libraryBrowseId
                val verticalInset = dp(if (libraryUsesSplit) 4 else 8)
                backgroundTintList = null
                background = android.graphics.drawable.InsetDrawable(
                    PhoneUi.rippleSurface(
                        this@PhoneLibraryActivity,
                        if (activeTab) libraryTheme.accent else PhoneUi.CANVAS,
                        radius = 24,
                        darkRipple = activeTab
                    ),
                    0,
                    verticalInset,
                    0,
                    verticalInset
                )
                setTextColor(if (activeTab) libraryTheme.onAccent else PhoneUi.TEXT)
                isSelected = activeTab
            }
        }

        if (libraryStationList.adapter !== libraryStationAdapter) {
            libraryStationList.adapter = libraryStationAdapter
        }
        val visibleStations =
            if (libraryBrowseId == "favorites") repo.starred() else repo.all()
        libraryStationAdapter.update(visibleStations)

        val stationLayout = libraryStationList.layoutManager as? LinearLayoutManager
        val firstVisibleRow =
            stationLayout?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        pendingLibraryPosition?.let { savedPosition ->
            libraryStationList.layoutManager?.onRestoreInstanceState(savedPosition)
            pendingLibraryPosition = null
        }
        if (!collectionPickerOpen) {
            if (libraryArtworkReady) {
                if (libraryArtwork.isMoving) {
                    // Keep the main thread clear for smooth 3D cube frames; flush list follow
                    // and off-screen prefetch as soon as the turn finishes.
                    deferredPostMotionWork = true
                    deferredFollowCenter = deferredFollowCenter || needsCentering
                    deferredFollowStationId = playbackStationId
                } else {
                    if (firstVisibleRow == RecyclerView.NO_POSITION) {
                        libraryStationAdapter.prefetchAhead(0, 31)
                    } else {
                        libraryStationAdapter.prefetchAhead(
                            firstVisibleRow,
                            (stationLayout?.findLastVisibleItemPosition() ?: firstVisibleRow) + 31
                        )
                    }
                    followActiveStation(needsCentering, playbackStationId)
                }
            } else {
                prepareInitialStationArt(needsCentering, playbackStationId)
            }
        }

        libraryEmptyLabel.visibility =
            if (!emptyLibrary && visibleStations.isEmpty()) View.VISIBLE else View.GONE
        libraryEmptyLabel.text = when (libraryBrowseId) {
            "favorites" -> "No favorites yet. Tap a station heart to add one."
            else -> "Your library is empty. Open Settings > Playlists to add a playlist."
        }
        libraryEmptyLabel.setOnClickListener(null)
        libraryEmptyLabel.isClickable = false
        libraryEmptyLabel.isFocusable = false

        val pickerRevision =
            "${prefs.starredIds}${prefs.activeBrowseParent}${prefs.playMode}" +
                "${prefs.mostListenedModeEnabled}${repo.revisions.value}"
        if (pickerRevision != libraryPickerRevision) {
            libraryPickerRevision = pickerRevision
            rebuildChooser()
        }
        if (!emptyLibrary) {
            scheduleHelpWalkthrough()
        }
    }

    /** Reveal cached images or station fallbacks immediately; warm upcoming rows asynchronously. */
    private fun prepareInitialStationArt(centerActive: Boolean, stationId: String?) {
        if (libraryArtworkPreparing) return
        libraryArtworkPreparing = true
        libraryArtworkReady = true
        libraryStationList.visibility = View.VISIBLE
        followActiveStation(centerActive, stationId)

        libraryStationList.post {
            val stationLayout = libraryStationList.layoutManager as? LinearLayoutManager
            val firstRow = stationLayout?.findFirstVisibleItemPosition()
                ?.takeIf { it >= 0 } ?: 0
            val centeredRow = if (centerActive) {
                stationId?.let(libraryStationAdapter::positionOf) ?: -1
            } else {
                -1
            }
            val rangeStart =
                (if (centeredRow >= 0) centeredRow - 32 else firstRow).coerceAtLeast(0)
            val rangeEnd = if (centeredRow >= 0) centeredRow + 32 else rangeStart + 31

            lifecycleScope.launch {
                libraryStationAdapter.prepareInitialArtwork(
                    rangeStart,
                    rangeEnd,
                    if (centeredRow >= 0) centeredRow else firstRow
                )
                if (isFinishing || isDestroyed) return@launch

                libraryStationAdapter.refreshRange(rangeStart, rangeEnd)
                val nextRangeStart =
                    if (centeredRow >= 0) (centeredRow - 16).coerceAtLeast(0) else rangeStart
                libraryStationAdapter.prefetchAhead(nextRangeStart, nextRangeStart + 31)
                libraryArtworkPreparing = false
            }
        }
    }

    private fun flushDeferredPostMotionWork() {
        if (!deferredPostMotionWork || collectionPickerOpen || !::libraryStationList.isInitialized) return
        deferredPostMotionWork = false
        val center = deferredFollowCenter
        val stationId = deferredFollowStationId
        deferredFollowCenter = false
        deferredFollowStationId = null
        val stationLayout = libraryStationList.layoutManager as? LinearLayoutManager
        val firstVisibleRow =
            stationLayout?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        if (firstVisibleRow == RecyclerView.NO_POSITION) {
            libraryStationAdapter.prefetchAhead(0, 31)
        } else {
            libraryStationAdapter.prefetchAhead(
                firstVisibleRow,
                (stationLayout?.findLastVisibleItemPosition() ?: firstVisibleRow) + 31
            )
        }
        followActiveStation(center, stationId)
    }

    private fun followActiveStation(centerActive: Boolean, stationId: String?) {
        if (!centerActive) {
            libraryStationFollow.reveal(
                libraryStationList,
                libraryStationAdapter,
                libraryBrowseId,
                stationId,
                scrollOnInitialSelection = false
            )
            return
        }

        intent.removeExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION)
        libraryStationFollow.centerBeforeDraw(
            libraryStationList,
            libraryStationAdapter,
            libraryBrowseId,
            stationId
        )
    }

    private fun librarySelectionMark(): View =
        PhoneUi.icon(this, LibraryResources.drawable.ic_check, "").apply {
            imageTintList = android.content.res.ColorStateList.valueOf(
                AppearanceTheme.current(this@PhoneLibraryActivity).accent
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
        }

    private fun rebuildChooser() {
        libraryCollectionPicker.removeAllViews()
        libraryCollectionPicker.setPadding(dp(12), dp(12), dp(12), dp(12))
        libraryCollectionPicker.background = PhoneUi.shape(this, PhoneUi.SURFACE, 18)

        val pickerHeading = PhoneUi.row(this)
        pickerHeading.addView(
            PhoneUi.heading(this, "Playback collection"),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        pickerHeading.addView(PhoneUi.button(this, "Cancel") { showChooser(false) })
        libraryCollectionPicker.addView(pickerHeading)
        libraryCollectionPicker.addView(
            PhoneUi.text(this, "Choose what plays next", 14f, true)
        )

        fun stationCountLabel(count: Int) = if (count == 1) "1 station" else "$count stations"
        val collectionEntries = buildList {
            add(StreamingRadioService.ROUTE_CATALOG to stationCountLabel(repo.all().size))
            add(StreamingRadioService.ROUTE_STARRED to stationCountLabel(repo.starred().size))
            for (source in repo.playlists()) {
                val count = repo.sourceStations(source.id).size
                add("/playlist/${source.id}" to stationCountLabel(count))
            }
        }
        collectionEntries.forEach { (parent, detail) ->
            val collectionSelected = parent == prefs.activeBrowseParent ||
                (parent == StreamingRadioService.ROUTE_CATALOG &&
                    prefs.activeBrowseParent.isBlank())
            val collectionRow = PhoneUi.row(this).apply {
                minimumHeight = dp(72)
                isClickable = true
                isFocusable = true
                isSelected = collectionSelected
                background = PhoneUi.rippleSurface(this@PhoneLibraryActivity, PhoneUi.CANVAS, 8)
                PhoneUi.exposeButtonRole(this)
                contentDescription =
                    "${collectionLabel(parent)}, $detail${if (collectionSelected) ", selected" else ""}"
                setOnClickListener {
                    if (chooseCollection(parent)) showChooser(false)
                }
            }
            val collectionLabels = PhoneUi.column(this)
            collectionLabels.addView(PhoneUi.text(this, collectionLabel(parent), 18f))
            collectionLabels.addView(PhoneUi.text(this, detail, 14f, true))
            collectionRow.addView(collectionLabels, LinearLayout.LayoutParams(0, -2, 1f))
            if (collectionSelected) collectionRow.addView(librarySelectionMark())
            libraryCollectionPicker.addView(collectionRow)
            libraryCollectionPicker.addView(PhoneUi.divider(this))
        }

        libraryCollectionPicker.addView(PhoneUi.gap(this, 12))
        libraryCollectionPicker.addView(
            PhoneUi.text(this, "Play mode", 16f).apply {
                setTypeface(typeface, Typeface.BOLD)
            }
        )
        QueuePlayMode.available(prefs.mostListenedModeEnabled).forEach { mode ->
            val modeSelected = prefs.playMode == mode
            val modeDescription = when (mode) {
                QueuePlayMode.SAVED_ORDER -> "Plays in your saved station order"
                QueuePlayMode.MOST_LISTENED ->
                    "Ranked by listening time (All stations and Favorites)"
                QueuePlayMode.SHUFFLE -> "Shuffles stations without repeats"
            }
            val modeRow = PhoneUi.row(this).apply {
                minimumHeight = dp(64)
                isClickable = true
                isFocusable = true
                isSelected = modeSelected
                background = PhoneUi.rippleSurface(this@PhoneLibraryActivity, PhoneUi.CANVAS, 8)
                PhoneUi.exposeButtonRole(this)
                contentDescription =
                    "Play mode: ${mode.label}${if (modeSelected) ", selected" else ""}"
                setOnClickListener {
                    prefs.playMode = mode
                    renderContent()
                    refreshPlaybackUi()
                }
            }
            val modeLabels = PhoneUi.column(this)
            modeLabels.addView(PhoneUi.text(this, mode.label, 16f))
            modeLabels.addView(PhoneUi.text(this, modeDescription, 13f, true))
            modeRow.addView(modeLabels, LinearLayout.LayoutParams(0, -2, 1f))
            if (modeSelected) modeRow.addView(librarySelectionMark())
            libraryCollectionPicker.addView(modeRow)
            libraryCollectionPicker.addView(PhoneUi.divider(this))
        }
        libraryCollectionPicker.addView(
            PhoneUi.text(
                this,
                "Your current station stays when it is in the collection.",
                14f,
                true
            )
        )
    }

    /** Cap the scrolling header so the station list retains room on short displays. */
    private class LibraryBody(context: android.content.Context) : LinearLayout(context) {
        val headerContent = PhoneUi.column(context)
        private val libraryHeaderScroll = ScrollView(context).apply {
            addView(headerContent)
        }

        init {
            orientation = VERTICAL
            addView(libraryHeaderScroll, LayoutParams(-1, -2))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            headerContent.measure(
                widthMeasureSpec,
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val bodyHeight = View.MeasureSpec.getSize(heightMeasureSpec)
            val maximumHeaderHeight =
                (bodyHeight - PhoneUi.dp(context, 96)).coerceAtLeast(0)
            libraryHeaderScroll.layoutParams.height =
                minOf(headerContent.measuredHeight, maximumHeaderHeight)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
