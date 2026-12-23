package com.impostorlabs.streamingradio.phone

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.app.MediaRouteChooserDialogFragment
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.app.MediaRouteControllerDialogFragment
import androidx.mediarouter.app.MediaRouteDialogFactory
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Provides one unified Apple AirPlay-style sheet for both initial Cast selection and active speaker control. */
internal object PhoneCastReceiverDialogFactory : MediaRouteDialogFactory() {
    override fun onCreateChooserDialogFragment(): MediaRouteChooserDialogFragment =
        PhoneCastChooserDialogFragment()

    override fun onCreateControllerDialogFragment(): MediaRouteControllerDialogFragment =
        PhoneCastReceiverDialogFragment()
}

class PhoneCastChooserDialogFragment : MediaRouteChooserDialogFragment() {
    override fun onCreateChooserDialog(context: Context, savedInstanceState: Bundle?):
        MediaRouteChooserDialog = PhoneCastChooserDialog(context)

    override fun dismiss() {
        (dialog as? PhoneCastChooserDialog)?.allowExplicitDismiss()
        super.dismiss()
    }

    override fun dismissAllowingStateLoss() {
        (dialog as? PhoneCastChooserDialog)?.allowExplicitDismiss()
        super.dismissAllowingStateLoss()
    }

    override fun dismissNow() {
        (dialog as? PhoneCastChooserDialog)?.allowExplicitDismiss()
        super.dismissNow()
    }

    override fun onDestroyView() {
        (dialog as? PhoneCastChooserDialog)?.allowExplicitDismiss()
        super.onDestroyView()
    }
}

class PhoneCastReceiverDialogFragment : MediaRouteControllerDialogFragment() {
    override fun onCreateControllerDialog(context: Context, savedInstanceState: Bundle?):
        MediaRouteControllerDialog = PhoneCastReceiverDialog(context)

    override fun dismiss() {
        (dialog as? PhoneCastReceiverDialog)?.allowExplicitDismiss()
        super.dismiss()
    }

    override fun dismissAllowingStateLoss() {
        (dialog as? PhoneCastReceiverDialog)?.allowExplicitDismiss()
        super.dismissAllowingStateLoss()
    }

    override fun dismissNow() {
        (dialog as? PhoneCastReceiverDialog)?.allowExplicitDismiss()
        super.dismissNow()
    }

    override fun onDestroyView() {
        (dialog as? PhoneCastReceiverDialog)?.allowExplicitDismiss()
        super.onDestroyView()
    }
}

/**
 * Initial Cast chooser hosting the exact same [UnifiedCastSheetController] as [PhoneCastReceiverDialog].
 * Connecting to a speaker morphs smoothly in place inside this window with zero dialog swap.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PhoneCastChooserDialog(context: Context) :
    MediaRouteChooserDialog(context, R.style.ThemeOverlay_StreamingRadioPhone_CastController) {

    var onConnectedTransitionToSpeakers: (() -> Unit)? = null
    internal var routesOverrideForTest: (() -> List<PhoneCastSpeakerState.AvailableSpeaker>)?
        get() = sheet.routesOverrideForTest
        set(value) { sheet.routesOverrideForTest = value }
    internal var selectRouteHandlerForTest: ((String) -> Boolean)?
        get() = sheet.selectRouteHandlerForTest
        set(value) { sheet.selectRouteHandlerForTest = value }
    internal var isSessionReadyForTest: (() -> Boolean)?
        get() = sheet.isSessionReadyForTest
        set(value) { sheet.isSessionReadyForTest = value }
    internal var snapshotOverrideForTest: ((CastSession?, Boolean) -> PhoneCastRouting.FullSpeakerSnapshot)?
        get() = sheet.snapshotOverrideForTest
        set(value) { sheet.snapshotOverrideForTest = value }

    private var explicitDismissAllowed = false
    private var attached = false

    internal val sheet = UnifiedCastSheetController(
        context = context,
        selectorProvider = { routeSelector },
        isShowingProvider = { isShowing },
        onRequestDismiss = { dismissExplicitly() },
        onSessionConnectedCallback = { onConnectedTransitionToSpeakers?.invoke() }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        setContentView(sheet.createView())
        sheet.applyWindowStyle(window)
        sheet.refresh()
    }

    override fun onStart() {
        explicitDismissAllowed = false
        super.onStart()
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        attached = true
        sheet.applyWindowStyle(window)
        sheet.onStart()
    }

    override fun onStop() {
        attached = false
        sheet.onStop()
        super.onStop()
    }

    override fun refreshRoutes() {
        if (attached) sheet.refresh()
    }

    internal fun refreshChooserUi() = sheet.refresh()

    internal fun checkReadyForSpeakersTransition() = sheet.checkConnectReadiness()

    internal fun allowExplicitDismiss() {
        explicitDismissAllowed = true
    }

    internal fun dismissExplicitly() {
        explicitDismissAllowed = true
        super.dismiss()
    }

    private fun isHostActivityFinishing(): Boolean {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx.isFinishing || ctx.isDestroyed
            ctx = ctx.baseContext
        }
        return false
    }

    override fun cancel() {
        explicitDismissAllowed = true
        super.cancel()
    }

    override fun dismiss() {
        if (!explicitDismissAllowed && isShowing && !isHostActivityFinishing()) {
            // Keep the unified sheet open seamlessly across initial connect, speaker switches,
            // and handoff to This Phone until explicitly closed by the user or DialogFragment.
            // Avoids inspecting stack frames, which breaks under R8 horizontal class merging.
            sheet.rebindAndRefresh()
            sheet.checkConnectReadiness()
            return
        }
        super.dismiss()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (sheet.handleVolumeKeyDown(keyCode)) true else super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (sheet.handleVolumeKeyUp(keyCode)) true else super.onKeyUp(keyCode, event)
}

/**
 * Active Cast controller dialog hosting the exact same [UnifiedCastSheetController].
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PhoneCastReceiverDialog(context: Context) :
    MediaRouteControllerDialog(context, R.style.ThemeOverlay_StreamingRadioPhone_CastController) {

    internal var memberVolumeHandlerForTest: ((String?, String, String, Int) -> Boolean)?
        get() = sheet.memberVolumeHandlerForTest
        set(value) { sheet.memberVolumeHandlerForTest = value }
    internal var snapshotOverrideForTest: ((CastSession?, Boolean) -> PhoneCastRouting.FullSpeakerSnapshot)?
        get() = sheet.snapshotOverrideForTest
        set(value) { sheet.snapshotOverrideForTest = value }

    private var chromeAdapter: AndroidXChromeAdapter? = null
    private var explicitDismissAllowed = false

    internal val sheet = UnifiedCastSheetController(
        context = context,
        selectorProvider = { null },
        isShowingProvider = { isShowing },
        onRequestDismiss = { dismissExplicitly() },
        onBeforeRefresh = { chromeAdapter?.enforceHidden() }
    )

    init {
        setVolumeControlEnabled(false)
    }

    override fun onCreateMediaControlView(savedInstanceState: Bundle?): View {
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        return sheet.createView()
    }

    override fun onStart() {
        explicitDismissAllowed = false
        super.onStart()
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        sheet.applyWindowStyle(window)
        chromeAdapter?.detach()
        chromeAdapter = AndroidXChromeAdapter(this).also { it.attach() }
        sheet.onStart()
    }

    override fun onStop() {
        chromeAdapter?.detach()
        chromeAdapter = null
        sheet.onStop()
        super.onStop()
    }

    internal fun allowExplicitDismiss() {
        explicitDismissAllowed = true
    }

    internal fun dismissExplicitly() {
        explicitDismissAllowed = true
        super.dismiss()
    }

    private fun isHostActivityFinishing(): Boolean {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx.isFinishing || ctx.isDestroyed
            ctx = ctx.baseContext
        }
        return false
    }

    override fun cancel() {
        explicitDismissAllowed = true
        super.cancel()
    }

    override fun dismiss() {
        if (!explicitDismissAllowed && isShowing && !isHostActivityFinishing()) {
            // Keep the unified sheet open seamlessly across speaker switches and handoff to
            // This Phone until explicitly closed by the user or DialogFragment.
            // Avoids inspecting stack frames, which breaks under R8 horizontal class merging.
            sheet.rebindAndRefresh()
            return
        }
        super.dismiss()
    }

    internal fun stopForTest() = onStop()
    internal fun startForTest() = onStart()
    internal fun rebindCurrentSessionForTest() = sheet.rebindCurrentSession()
    internal fun applySpeakerSnapshotForTest(
        full: PhoneCastRouting.FullSpeakerSnapshot,
        coordinator: PhoneCastSpeakerCoordinator? = null
    ) = sheet.applySpeakerSnapshotForTest(full, coordinator)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (sheet.handleVolumeKeyDown(keyCode)) true else super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (sheet.handleVolumeKeyUp(keyCode)) true else super.onKeyUp(keyCode, event)

    /**
     * Narrow compatibility adapter for AndroidX MediaRouteControllerDialog's internal chrome.
     * Hides stock title/controls/buttonPanel (including guarding against update() resurrecting
     * AndroidX's Disconnect button) and clears opaque container backgrounds.
     */
    private class AndroidXChromeAdapter(private val dialog: MediaRouteControllerDialog) {
        private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        private var attachedDecor: View? = null

        private val hiddenResourceNames = listOf(
            "mr_title_bar",
            "mr_default_control",
            "mr_control_divider",
            "mr_volume_control",
            "mr_control_playback_ctrl",
            "buttonPanel"
        )
        private val transparentContainerNames = listOf(
            "mr_expandable_area",
            "mr_dialog_area",
            "mr_custom_control"
        )

        fun attach() {
            enforceHidden()
            val decor = dialog.window?.decorView ?: return
            attachedDecor = decor
            val listener = ViewTreeObserver.OnPreDrawListener {
                enforceHidden()
                true
            }
            preDrawListener = listener
            decor.viewTreeObserver.addOnPreDrawListener(listener)
        }

        fun detach() {
            val decor = attachedDecor
            val listener = preDrawListener
            if (decor != null && listener != null && decor.viewTreeObserver.isAlive) {
                decor.viewTreeObserver.removeOnPreDrawListener(listener)
            }
            preDrawListener = null
            attachedDecor = null
        }

        fun enforceHidden() {
            val ctx = dialog.context
            hiddenResourceNames.forEach { name ->
                val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
                if (id != 0) {
                    dialog.findViewById<View>(id)?.let { view ->
                        if (view.visibility != View.GONE) view.visibility = View.GONE
                    }
                }
            }
            val dialogAreaId = ctx.resources.getIdentifier("mr_dialog_area", "id", ctx.packageName)
            listOf(android.R.id.button1, android.R.id.button2, android.R.id.button3).forEach { id ->
                dialog.findViewById<View>(id)?.let { view ->
                    if (view.visibility != View.GONE) view.visibility = View.GONE
                    (view.parent as? View)?.let { parent ->
                        if (parent.id != android.R.id.content && parent.id != dialogAreaId &&
                            parent.visibility != View.GONE
                        ) {
                            parent.visibility = View.GONE
                        }
                    }
                }
            }
            transparentContainerNames.forEach { name ->
                val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
                if (id != 0) {
                    dialog.findViewById<View>(id)?.let { view ->
                        if (view.background !is ColorDrawable ||
                            (view.background as? ColorDrawable)?.color != Color.TRANSPARENT
                        ) {
                            view.setBackgroundColor(Color.TRANSPARENT)
                        }
                        if (name == "mr_expandable_area") {
                            view.setOnClickListener {
                                (dialog as? PhoneCastReceiverDialog)?.dismissExplicitly() ?: dialog.dismiss()
                            }
                        }
                    }
                }
            }
        }
    }

    internal companion object {
        val MODAL_SURFACE = UnifiedCastSheetController.SHEET_SURFACE
        val MODAL_CARD = UnifiedCastSheetController.GROUP_CARD
        val MODAL_ROW = UnifiedCastSheetController.GROUP_CARD
        const val MODAL_BORDER = UnifiedCastSheetController.SHEET_BORDER
        const val RIPPLE_COLOR = UnifiedCastSheetController.RIPPLE_COLOR
        const val VOLUME_SETTLE_MS = UnifiedCastSheetController.VOLUME_SETTLE_MS
        const val MEMBER_VOLUME_COALESCE_MS = UnifiedCastSheetController.MEMBER_VOLUME_COALESCE_MS

        internal fun stabilizeDisplaySnapshot(
            raw: PhoneCastSpeakerState.Snapshot,
            override: PhoneCastSpeakerCoordinator.PendingVisualOverride,
            cachedActive: Map<String, PhoneCastSpeakerState.ActiveSpeaker>,
            cachedAvailable: Map<String, PhoneCastSpeakerState.AvailableSpeaker>,
            previousActiveOrder: List<String> = emptyList()
        ): PhoneCastSpeakerState.Snapshot = UnifiedCastSheetController.stabilizeDisplaySnapshot(
            raw, override, cachedActive, cachedAvailable, previousActiveOrder
        )
    }
}

/**
 * Shared Apple AirPlay-style Audio Output Sheet controller powering both idle and active Cast states
 * inside a single visual design with zero dialog-swap flicker and automatic connection retries.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class UnifiedCastSheetController(
    private val context: Context,
    private val selectorProvider: () -> MediaRouteSelector?,
    private val isShowingProvider: () -> Boolean,
    private val onRequestDismiss: () -> Unit,
    private val onBeforeRefresh: (() -> Unit)? = null,
    private val onSessionConnectedCallback: (() -> Unit)? = null
) {
    internal var routesOverrideForTest: (() -> List<PhoneCastSpeakerState.AvailableSpeaker>)? = null
    internal var selectRouteHandlerForTest: ((String) -> Boolean)? = null
    internal var isSessionReadyForTest: (() -> Boolean)? = null
    internal var memberVolumeHandlerForTest: ((String?, String, String, Int) -> Boolean)? = null
    internal var snapshotOverrideForTest: ((CastSession?, Boolean) -> PhoneCastRouting.FullSpeakerSnapshot)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var artworkScope: CoroutineScope? = null

    private var cast: CastSession? = null
    private var client: RemoteMediaClient? = null
    private var statusConfirmedSession: CastSession? = null
    private var statusConfirmedClient: RemoteMediaClient? = null

    private var panelView: ModalPanelLayout? = null
    private var headerSubtitle: TextView? = null
    private var nowArtView: ImageView? = null
    private var nowTitle: TextView? = null
    private var nowSubtitle: TextView? = null
    private var transportBtn: ImageButton? = null
    private var masterVolRow: LinearLayout? = null
    private var slider: SeekBar? = null
    private var label: TextView? = null
    private var volumePct: TextView? = null

    private var opBanner: LinearLayout? = null
    private var opBannerSpinner: ProgressBar? = null
    private var opBannerText: TextView? = null
    private var opBannerCancelWrap: FrameLayout? = null

    private var speakersHeaderRow: LinearLayout? = null
    private var addAllWrap: FrameLayout? = null
    private var addAllText: TextView? = null
    private var speakersCard: LinearLayout? = null
    private var thisPhoneRow: LinearLayout? = null
    private var thisPhoneIcon: ImageView? = null
    private var thisPhoneSub: TextView? = null
    private var thisPhoneIndicator: AirPlayCheckCircle? = null
    private var thisPhoneSpinner: ProgressBar? = null
    private var thisPhoneDivider: View? = null
    private var speakersListContainer: LinearLayout? = null

    private var groupsHeader: TextView? = null
    private var groupsCard: LinearLayout? = null
    private var groupsListContainer: LinearLayout? = null
    private var displaysHeader: TextView? = null
    private var displaysCard: LinearLayout? = null
    private var displaysListContainer: LinearLayout? = null
    private var searchingRow: LinearLayout? = null
    private var emptyStateView: TextView? = null

    private var footerWrap: LinearLayout? = null
    private var footerDivider: View? = null
    private var idleDoneBtn: TextView? = null
    private var disconnectBtn: TextView? = null
    private var stopCastingBtn: TextView? = null

    private var scrollView: AnchoredScrollView? = null
    private var bodyContentView: LinearLayout? = null
    private var pendingScrollAnchorListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pendingScrollAnchor: Pair<View, Int>? = null
    private var interactionAnchorPrimary: View? = null
    private var interactionAnchorFallback: View? = null
    private var interactionAnchorExpiresMs = 0L

    private var routingListener: (() -> Unit)? = null
    private var fallbackAxRouter: MediaRouter? = null
    private var fallbackAxCallback: MediaRouter.Callback? = null
    private var sessionListenerRegistered = false

    // Initial connect + bounded auto-retry state (for idle -> active seamless transition)
    private var connectingRouteId: String? = null
    private val pendingPostConnectAdds = mutableListOf<Pair<String, String>>()
    private var connectingRouteName: String? = null
    private var connectRetryAttempt = 0
    private var connectAwaitingRetry = false
    private var connectedSinceMs = 0L
    private var connectTimeoutRunnable: Runnable? = null
    private var connectRetryRunnable: Runnable? = null
    private var readyPollRunnable: Runnable? = null
    private var notifiedConnectedForCurrentAttempt = false

    private var lastLoggedSpeakersSummary: String? = null
    private var localErrorNotice: String? = null
    private var lastCastingVisualMode: Boolean? = null
    private var activeSessionSinceMs = 0L
    private var lastArtworkSignature: String? = null
    private val stickyKnownGroups = linkedMapOf<String, UnifiedEntry>()
    private val stickyKnownSpeakers = linkedMapOf<String, UnifiedEntry>()
    private val stickyKnownDisplays = linkedMapOf<String, UnifiedEntry>()

    // Volume gesture state (preserved verbatim for mid-drag ownership safety)
    private var volumeAttachmentEpoch = 0
    private var groupTouchInProgress = false
    private var groupTouchInvalidated = false
    private var groupDragSession: CastSession? = null
    private var groupDragClient: RemoteMediaClient? = null
    private var groupVolumeOptimisticValue = 0
    private var groupVolumeSettleUntilMs = 0L
    private var groupSettleSession: CastSession? = null
    private var groupSettleClient: RemoteMediaClient? = null
    private var groupVolumeSettleRunnable: Runnable? = null

    private data class ActiveMemberDrag(
        val session: CastSession?,
        val client: RemoteMediaClient?,
        val controllerId: String?,
        val writableAxRouteId: String,
        val volMax: Int
    )

    private val memberTouchInProgress = linkedSetOf<String>()
    private val activeMemberDrags = mutableMapOf<String, ActiveMemberDrag>()
    private val boundMemberDragIdentities = mutableMapOf<String, ActiveMemberDrag>()
    private val memberSettleUntilMs = mutableMapOf<String, Long>()
    private val memberPendingVolumeRunnables = mutableMapOf<String, Runnable>()
    private val memberLastWriteMs = mutableMapOf<String, Long>()
    private val masterDragMemberBaselines = mutableMapOf<String, Pair<Int, Int>>()
    private var masterDragStartProgress = 0

    private data class UnifiedEntry(
        val canonicalKey: String,
        val id: String,
        val name: String,
        val kind: PhoneCastSpeakerState.SpeakerKind,
        val subtitle: String?,
        val activeSpeaker: PhoneCastSpeakerState.ActiveSpeaker?,
        val availableSpeaker: PhoneCastSpeakerState.AvailableSpeaker?
    )

    private val speakerRowHolders = linkedMapOf<String, UnifiedSpeakerRowHolder>()
    private val groupRowHolders = linkedMapOf<String, UnifiedGroupRowHolder>()
    private val displayRowHolders = linkedMapOf<String, UnifiedGroupRowHolder>()
    private var displayedSpeakerKeys: List<String> = emptyList()
    private var displayedGroupKeys: List<String> = emptyList()
    private var displayedDisplayKeys: List<String> = emptyList()
    private var displayedInlineSliderKeys: Set<String> = emptySet()
    private val cachedActiveById = linkedMapOf<String, PhoneCastSpeakerState.ActiveSpeaker>()
    private val cachedAvailableById = linkedMapOf<String, PhoneCastSpeakerState.AvailableSpeaker>()
    private val cachedMemberVolumeByKey = mutableMapOf<String, Pair<Int, Int>>()
    private val rememberedSubtitles = mutableMapOf<String, String>()

    private val volumeListener = object : Cast.Listener() {
        override fun onVolumeChanged() = refresh()
        override fun onDeviceNameChanged() = rebindAndRefresh()
        override fun onApplicationStatusChanged() = rebindAndRefresh()
    }

    private val mediaListener = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            statusConfirmedSession = cast
            statusConfirmedClient = client
            refresh()
            checkConnectReadiness()
        }
        override fun onMetadataUpdated() = refresh()
    }

    private val castSessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = refresh()
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            rebindCurrentSession()
            refresh()
            checkConnectReadiness()
        }
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            handleInitialConnectFailure("startFailed:$error")
        }
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) = rebindAndRefresh()
        override fun onSessionResuming(session: CastSession, sessionId: String) = refresh()
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            rebindCurrentSession()
            refresh()
            checkConnectReadiness()
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            handleInitialConnectFailure("resumeFailed:$error")
        }
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    private fun dp(value: Int): Int = PhoneUi.dp(context, value)

    private fun accent(): Int = runCatching { AppearanceTheme.current(context).accent }
        .getOrDefault(0xff159fe0.toInt())

    private fun borderedShape(fill: Int, stroke: Int, radiusDp: Int, strokeWidthDp: Int = 1) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeWidthDp), stroke)
        }

    private fun rippleSurface(content: Drawable, rippleColor: Int = RIPPLE_COLOR): Drawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, content)

    private fun applyButtonSemantics(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }

    fun applyWindowStyle(window: android.view.Window?) {
        runCatching {
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0.62f)
                setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    fun createView(): View {
        val accentColor = accent()
        val largeFont = context.resources.configuration.fontScale >= 1.3f

        // 1. Sticky Header (identical across idle and active states)
        val headerWrap = PhoneUi.column(context).apply {
            setPadding(dp(20), dp(10), dp(12), dp(12))
        }
        val grabber = View(context).apply {
            background = PhoneUi.shape(context, GRABBER_COLOR, 999)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        headerWrap.addView(
            grabber,
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        )

        val headerTop = PhoneUi.row(context)
        val titleStack = PhoneUi.column(context)
        val heading = PhoneUi.text(context, context.getString(R.string.cast_speakers_title), 24f).apply {
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val subtitleTv = PhoneUi.text(context, context.getString(R.string.cast_speakers_this_phone), 13.5f, muted = true).apply {
            tag = "cast_header_subtitle"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerSubtitle = subtitleTv
        titleStack.addView(heading)
        titleStack.addView(subtitleTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        val closeIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_close)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rippleSurface(PhoneUi.shape(context, CLOSE_CIRCLE_BG, 999))
            isDuplicateParentStateEnabled = true
            setPadding(dp(9), dp(9), dp(9), dp(9))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val closeWrap = FrameLayout(context).apply {
            tag = "cast_dialog_close_btn"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.cast_speakers_close)
            applyButtonSemantics(this)
            addView(closeIcon, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
            setOnClickListener { onRequestDismiss() }
        }
        headerTop.addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        headerTop.addView(closeWrap, LinearLayout.LayoutParams(dp(48), dp(48)))
        headerWrap.addView(headerTop)

        // Quiet status/error banner (only shown for bulk-add Cancel, active switch/handoff, or final error)
        val banner = PhoneUi.row(context).apply {
            tag = "cast_operation_banner"
            background = PhoneUi.shape(context, GROUP_CARD, 14)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
        }
        val bannerTv = PhoneUi.text(context, "", 13f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val cancelText = TextView(context).apply {
            text = context.getString(R.string.cast_speakers_action_cancel)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(accentColor)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val cancelWrap = FrameLayout(context).apply {
            tag = "cast_bulk_cancel_btn"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.cast_speakers_action_cancel)
            applyButtonSemantics(this)
            background = rippleSurface(PhoneUi.shape(context, Color.TRANSPARENT, 999))
            addView(cancelText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            setOnClickListener {
                PhoneCastRouting.currentOrNull()?.speakerCoordinator?.cancelBulkAddRemaining()
                refresh()
            }
            visibility = View.GONE
        }
        opBanner = banner
        opBannerSpinner = spinner
        opBannerText = bannerTv
        opBannerCancelWrap = cancelWrap
        banner.addView(spinner, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        banner.addView(bannerTv, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        banner.addView(cancelWrap)
        headerWrap.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); marginEnd = dp(8) })

        val headerDivider = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        }

        // 2. Scrollable Middle Body
        val bodyCol = PhoneUi.column(context).apply {
            setPadding(dp(16), dp(2), dp(16), dp(14))
        }

        // Compact Now Playing Card (consistent in both idle & active states; smoothly reveals pill volume bar)
        val nowCard = PhoneUi.column(context).apply {
            background = borderedShape(GROUP_CARD, GROUP_CARD_BORDER, 18, strokeWidthDp = 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val nowTop = PhoneUi.row(context)
        val artThumb = ImageView(context).apply {
            tag = "cast_now_playing_art"
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 10)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        nowArtView = artThumb

        val nowTextCol = PhoneUi.column(context)
        val titleTv = PhoneUi.text(context, context.getString(R.string.app_name), 15f).apply {
            tag = "cast_now_playing_title"
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12.5f, muted = true).apply {
            tag = "cast_now_playing_subtitle"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nowTitle = titleTv
        nowSubtitle = subTv
        nowTextCol.addView(titleTv)
        nowTextCol.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        val playPause = ImageButton(context).apply {
            tag = "cast_dialog_transport"
            setImageResource(R.drawable.ic_transport_play)
            imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rippleSurface(PhoneUi.shape(context, TRANSPORT_CIRCLE_BG, 999))
            contentDescription = context.getString(R.string.cast_speakers_play)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setOnClickListener { handleTransportTap() }
        }
        transportBtn = playPause
        nowTop.addView(artThumb, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
        nowTop.addView(nowTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        nowTop.addView(playPause, LinearLayout.LayoutParams(dp(48), dp(48)))
        nowCard.addView(nowTop)

        // Hidden semantic label preserved for tests & accessibility
        val volLabel = TextView(context).apply {
            tag = "cast_receiver_volume_label"
            text = context.getString(R.string.cast_speakers_volume_single)
            visibility = View.GONE
        }
        label = volLabel
        nowCard.addView(volLabel)

        // Apple-style thick-track pill Master Volume Bar (always laid out so card height never shifts)
        val volRow = PhoneUi.row(context).apply {
            visibility = View.VISIBLE
            alpha = 0.4f
        }
        val volLowIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_volume_low)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val volSeek = createAppleVolumeSeekBar(accentColor, heightDp = 7).apply {
            tag = "cast_receiver_volume"
            contentDescription = context.getString(R.string.cast_speakers_volume_desc)
            max = 50
            isEnabled = false
            setOnSeekBarChangeListener(createMasterVolumeListener())
        }
        val volHighIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_volume)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val pctTv = PhoneUi.text(context, "0%", 12.5f, muted = true).apply {
            tag = "cast_receiver_volume_pct"
            gravity = Gravity.END
            minWidth = dp(38)
            PhoneUi.applyTabularNumbers(this)
        }
        slider = volSeek
        volumePct = pctTv
        masterVolRow = volRow
        volRow.addView(volLowIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        volRow.addView(volSeek, LinearLayout.LayoutParams(0, -2, 1f))
        volRow.addView(volHighIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(8); marginEnd = dp(6) })
        volRow.addView(pctTv, LinearLayout.LayoutParams(-2, -2))
        nowCard.addView(volRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        bodyCol.addView(nowCard)

        // Section 1 (TOP): GROUPS (shown first at top so speaker groups are always 1 tap away!)
        val grpHeader = sectionHeader(context.getString(R.string.cast_sheet_section_groups)).apply {
            tag = "cast_groups_displays_header"
            setPadding(dp(6), 0, dp(6), 0)
            visibility = View.GONE
        }
        groupsHeader = grpHeader
        bodyCol.addView(grpHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(6) })

        val grpCard = PhoneUi.column(context).apply {
            background = borderedShape(GROUP_CARD, GROUP_CARD_BORDER, 18, strokeWidthDp = 1)
            clipToOutline = true
            visibility = View.GONE
        }
        val grpList = PhoneUi.column(context).apply {
            tag = "cast_groups_displays_list"
        }
        groupsCard = grpCard
        groupsListContainer = grpList
        grpCard.addView(grpList)
        bodyCol.addView(grpCard)

        // Section 2: SPEAKERS + quiet right-aligned blue "Add All" text button
        val spkHeader = PhoneUi.row(context).apply {
            minimumHeight = dp(36)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(2), 0)
        }
        spkHeader.addView(
            sectionHeader(context.getString(R.string.cast_sheet_section_speakers)),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val addAllLabel = TextView(context).apply {
            text = context.getString(R.string.cast_sheet_add_all)
            textSize = 13.5f
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(accentColor)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val addAllBtnWrap = FrameLayout(context).apply {
            tag = "cast_add_all_btn"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            background = rippleSurface(PhoneUi.shape(context, Color.TRANSPARENT, 999))
            setPadding(dp(8), dp(4), dp(6), dp(4))
            applyButtonSemantics(this)
            addView(addAllLabel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END))
            setOnClickListener { triggerBulkAdd() }
            visibility = View.GONE
        }
        addAllWrap = addAllBtnWrap
        addAllText = addAllLabel
        speakersHeaderRow = spkHeader
        spkHeader.addView(addAllBtnWrap)
        bodyCol.addView(spkHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(6) })

        // Inset Grouped SPEAKERS card: Row 0 = This Phone + Hairline Divider + Alphabetical Speakers
        val spkCard = PhoneUi.column(context).apply {
            background = borderedShape(GROUP_CARD, GROUP_CARD_BORDER, 18, strokeWidthDp = 1)
            clipToOutline = true
        }
        speakersCard = spkCard

        // Row 0: This Phone (always anchored at top of SPEAKERS!)
        val phoneRow = PhoneUi.row(context).apply {
            tag = "cast_play_here_chip"
            minimumHeight = dp(58)
            background = rippleSurface(ColorDrawable(Color.TRANSPARENT))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { handleThisPhoneTap() }
        }
        val phoneIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_phone_device)
            imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val phoneLabels = PhoneUi.column(context)
        phoneLabels.addView(PhoneUi.text(context, context.getString(R.string.cast_speakers_this_phone), 15f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val phoneSub = PhoneUi.text(context, context.getString(R.string.cast_sheet_this_phone_playing), 12.5f, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        phoneLabels.addView(phoneSub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        val phoneCheck = AirPlayCheckCircle(context, accentColor).apply {
            state = AirPlayCheckCircle.State.SELECTED
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val phoneSpin = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
            visibility = View.GONE
        }
        val phoneRightSlot = FrameLayout(context).apply {
            addView(phoneCheck, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            addView(phoneSpin, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }
        thisPhoneRow = phoneRow
        thisPhoneIcon = phoneIcon
        thisPhoneSub = phoneSub
        thisPhoneIndicator = phoneCheck
        thisPhoneSpinner = phoneSpin
        phoneRow.addView(phoneIcon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        phoneRow.addView(phoneLabels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        phoneRow.addView(phoneRightSlot, LinearLayout.LayoutParams(dp(28), dp(28)))
        spkCard.addView(phoneRow)

        val phoneDiv = insetDivider()
        thisPhoneDivider = phoneDiv
        spkCard.addView(phoneDiv)

        val spkList = PhoneUi.column(context).apply {
            tag = "cast_speakers_unified_list"
        }
        speakersListContainer = spkList
        spkCard.addView(spkList)
        bodyCol.addView(spkCard)

        // Section 3: DISPLAYS (TVs, Nest Hubs, tablets cleanly separated below speakers)
        val dispHeader = sectionHeader(context.getString(R.string.cast_sheet_section_displays)).apply {
            tag = "cast_displays_header"
            setPadding(dp(6), 0, dp(6), 0)
            visibility = View.GONE
        }
        displaysHeader = dispHeader
        bodyCol.addView(dispHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(6) })

        val dispCard = PhoneUi.column(context).apply {
            background = borderedShape(GROUP_CARD, GROUP_CARD_BORDER, 18, strokeWidthDp = 1)
            clipToOutline = true
            visibility = View.GONE
        }
        val dispList = PhoneUi.column(context).apply {
            tag = "cast_displays_list"
        }
        displaysCard = dispCard
        displaysListContainer = dispList
        dispCard.addView(dispList)
        bodyCol.addView(dispCard)

        // Searching / empty notice
        val searchRow = PhoneUi.row(context).apply {
            tag = "cast_chooser_searching_row"
            setPadding(dp(8), dp(14), dp(8), dp(6))
            visibility = View.GONE
        }
        val searchSpin = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
        }
        val searchTv = PhoneUi.text(context, context.getString(R.string.cast_chooser_searching), 13.5f, muted = true)
        searchRow.addView(searchSpin, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        searchRow.addView(searchTv, LinearLayout.LayoutParams(0, -2, 1f))
        searchingRow = searchRow
        bodyCol.addView(searchRow)

        val emptyTv = PhoneUi.text(context, "", 13f, muted = true).apply {
            tag = "cast_speakers_empty_state"
            setPadding(dp(6), dp(10), dp(6), dp(4))
            visibility = View.GONE
        }
        emptyStateView = emptyTv
        bodyCol.addView(emptyTv)

        val scrollBody = AnchoredScrollView(context).apply {
            tag = "cast_speakers_scroll_body"
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(Color.TRANSPARENT)
            onExplicitRevealRequest = {
                clearPendingScrollAnchor()
                clearInteractionAnchor()
            }
            onUserManualScroll = { clearInteractionAnchor() }
            addView(bodyCol, ViewGroup.LayoutParams(-1, -2))
        }
        scrollView = scrollBody
        bodyContentView = bodyCol

        // 3. Calm Bottom Footer (always same 48dp height so sheet & ScrollView never jump!)
        val footDiv = View(context).apply {
            setBackgroundColor(INSET_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            visibility = View.VISIBLE
        }
        footerDivider = footDiv

        val footWrap = PhoneUi.column(context).apply {
            tag = "cast_speakers_footer"
            setPadding(dp(16), dp(10), dp(16), dp(14))
            visibility = View.VISIBLE
        }
        val actions = LinearLayout(context).apply {
            orientation = if (largeFont) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val idleBtn = TextView(context).apply {
            tag = "cast_idle_done_btn"
            text = context.getString(R.string.phone_settings_done)
            textSize = 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = rippleSurface(PhoneUi.shape(context, GROUP_CARD, 16))
            minimumHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            applyButtonSemantics(this)
            setOnClickListener { onRequestDismiss() }
        }
        val discBtn = TextView(context).apply {
            tag = "cast_disconnect_btn"
            text = context.getString(R.string.cast_speakers_action_disconnect)
            textSize = 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = rippleSurface(PhoneUi.shape(context, GROUP_CARD, 16))
            minimumHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            applyButtonSemantics(this)
            setOnClickListener { handleDisconnectTap() }
        }
        val stopBtn = TextView(context).apply {
            tag = "cast_stop_casting_btn"
            text = context.getString(R.string.cast_speakers_action_stop)
            textSize = 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(SOFT_CORAL)
            background = rippleSurface(PhoneUi.shape(context, GROUP_CARD, 16))
            minimumHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            applyButtonSemantics(this)
            setOnClickListener { handleStopCastingTap() }
        }
        idleDoneBtn = idleBtn
        disconnectBtn = discBtn
        stopCastingBtn = stopBtn
        footerWrap = footWrap
        if (largeFont) {
            actions.addView(idleBtn, LinearLayout.LayoutParams(-1, -2))
            actions.addView(discBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            actions.addView(stopBtn, LinearLayout.LayoutParams(-1, -2))
        } else {
            actions.addView(idleBtn, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(discBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            actions.addView(stopBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        footWrap.addView(actions)

        val panel = ModalPanelLayout(
            context = context,
            headerView = headerWrap,
            headerDivider = headerDivider,
            scrollBody = scrollBody,
            bodyContent = bodyCol,
            footerDivider = footDiv,
            footerView = footWrap,
            largeFont = largeFont,
            onSwipeDismiss = { onRequestDismiss() }
        ).apply {
            tag = "cast_speakers_modal_panel"
            background = borderedShape(SHEET_SURFACE, SHEET_BORDER, radiusDp = 28, strokeWidthDp = 1)
            clipToOutline = true
            elevation = dp(16).toFloat()
            isClickable = true
            ViewCompat.setAccessibilityPaneTitle(this, context.getString(R.string.cast_speakers_title))
        }
        panelView = panel

        return FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(12), dp(8), dp(8))
            setOnClickListener { onRequestDismiss() }
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
    }

    private fun sectionHeader(text: String): TextView =
        PhoneUi.text(context, text, 12f, muted = true).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(SECTION_MUTED)
            letterSpacing = 0.08f
            ViewCompat.setAccessibilityHeading(this, true)
        }

    private fun insetDivider(): View = View(context).apply {
        setBackgroundColor(INSET_DIVIDER)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply {
            marginStart = dp(46)
        }
    }

    private fun createAppleVolumeSeekBar(accentColor: Int, heightDp: Int): SeekBar =
        SeekBar(context).apply {
            progressDrawable = PillTrackDrawable(
                trackColor = SLIDER_TRACK_BG,
                fillColor = accentColor,
                trackHeightPx = dp(heightDp).toFloat()
            )
            thumb = ColorDrawable(Color.TRANSPARENT)
            thumbOffset = 0
            splitTrack = false
            setPadding(dp(2), dp(14), dp(2), dp(14))
            minimumHeight = dp(48)
        }

    private fun createMasterVolumeListener(): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) {
                    if (groupTouchInProgress) {
                        val dragSession = groupDragSession
                        val dragClient = groupDragClient
                        if (groupTouchInvalidated ||
                            verifyLiveMutationOwnership(dragSession, dragClient) == null
                        ) {
                            groupTouchInvalidated = true
                            groupDragSession = null
                            groupDragClient = null
                            masterDragMemberBaselines.clear()
                            refresh()
                            return
                        }
                        val deltaFromStart = value - masterDragStartProgress
                        groupVolumeOptimisticValue = value
                        volumePct?.text = "${value * 2}%"
                        if (!applyRelativeMembersFromBaselines(deltaFromStart, immediate = false)) {
                            writeVolumeForBound(dragSession, dragClient, value)
                            syncVisibleMemberSlidersFromBaselines(deltaFromStart)
                        }
                    } else {
                        val live = ownedReceiver()
                        val remote = client
                        if (live == null || remote == null ||
                            verifyLiveMutationOwnership(live, remote) == null
                        ) {
                            refresh()
                            return
                        }
                        val delta = value - groupVolumeOptimisticValue
                        groupVolumeOptimisticValue = value
                        volumePct?.text = "${value * 2}%"
                        if (!adjustAllActiveSpeakersRelatively(delta, immediate = true)) {
                            writeVolumeForBound(live, remote, value)
                            syncVisibleMemberSlidersByDelta(delta)
                        }
                        scheduleGroupVolumeSettle(live, remote)
                    }
                } else if (!groupTouchInProgress && SystemClock.elapsedRealtime() >= groupVolumeSettleUntilMs) {
                    volumePct?.text = "${value * 2}%"
                }
            }

            override fun onStartTrackingTouch(view: SeekBar) {
                groupTouchInProgress = true
                val live = ownedReceiver()
                val remote = client
                if (live == null || remote == null) {
                    groupTouchInvalidated = true
                    groupDragSession = null
                    groupDragClient = null
                    masterDragMemberBaselines.clear()
                    refresh()
                    return
                }
                groupTouchInvalidated = false
                groupDragSession = live
                groupDragClient = remote
                masterDragStartProgress = view.progress
                groupVolumeOptimisticValue = view.progress
                captureMasterDragMemberBaselines()
                groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
            }

            override fun onStopTrackingTouch(view: SeekBar) {
                val dragSession = groupDragSession
                val dragClient = groupDragClient
                val wasValid = groupTouchInProgress && !groupTouchInvalidated
                val deltaFromStart = view.progress - masterDragStartProgress
                groupTouchInProgress = false
                groupTouchInvalidated = false
                groupDragSession = null
                groupDragClient = null
                if (!wasValid || verifyLiveMutationOwnership(dragSession, dragClient) == null) {
                    masterDragMemberBaselines.clear()
                    invalidateGroupVolumeGesture()
                    refresh()
                    return
                }
                groupVolumeOptimisticValue = view.progress
                volumePct?.text = "${view.progress * 2}%"
                if (!applyRelativeMembersFromBaselines(deltaFromStart, immediate = true)) {
                    writeVolumeForBound(dragSession, dragClient, view.progress)
                    syncVisibleMemberSlidersFromBaselines(deltaFromStart)
                }
                masterDragMemberBaselines.clear()
                scheduleGroupVolumeSettle(dragSession!!, dragClient!!)
            }
        }

    fun onStart() {
        panelView?.animate()?.cancel()
        panelView?.translationY = 0f
        lastCastingVisualMode = null
        activeSessionSinceMs = 0L
        stickyKnownGroups.clear()
        stickyKnownSpeakers.clear()
        stickyKnownDisplays.clear()
        pendingPostConnectAdds.clear()
        if (snapshotOverrideForTest == null && routesOverrideForTest == null) {
            seedStickyEntriesFromRoutingCache()
        }
        artworkScope?.cancel()
        artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        rebindCurrentSession()
        startRouteObservers()
        runCatching {
            val routing = PhoneCastRouting.currentOrNull()
            if (routing != null) {
                routing.registerSpeakerDialogObserver()
                val listener = {
                    rebindAndRefresh()
                    checkConnectReadiness()
                }
                routingListener = listener
                routing.listeners.add(listener)
            }
        }
        runCatching {
            if (!sessionListenerRegistered) {
                CastContext.getSharedInstance(context).sessionManager
                    .addSessionManagerListener(castSessionListener, CastSession::class.java)
                sessionListenerRegistered = true
            }
        }
        refresh()
    }

    fun onStop() {
        clearConnectAttempt()
        artworkScope?.cancel()
        artworkScope = null
        lastArtworkSignature = null
        clearPendingScrollAnchor()
        clearInteractionAnchor()
        scrollView?.clearFocusSuppression()
        volumeAttachmentEpoch += 1
        invalidateGroupVolumeGesture()
        cancelPendingMemberVolumes()
        routingListener?.let { listener ->
            runCatching {
                PhoneCastRouting.currentOrNull()?.let { routing ->
                    routing.listeners.remove(listener)
                    routing.unregisterSpeakerDialogObserver()
                }
            }
        }
        routingListener = null
        if (sessionListenerRegistered) {
            runCatching {
                CastContext.getSharedInstance(context).sessionManager
                    .removeSessionManagerListener(castSessionListener, CastSession::class.java)
            }
            sessionListenerRegistered = false
        }
        stopFallbackRouteObservers()
        detachListeners()
        cast = null
        client = null
        groupTouchInProgress = false
        groupTouchInvalidated = false
        groupDragSession = null
        groupDragClient = null
        memberTouchInProgress.clear()
        activeMemberDrags.clear()
        boundMemberDragIdentities.clear()
        memberSettleUntilMs.clear()
        displayedSpeakerKeys = emptyList()
        displayedGroupKeys = emptyList()
        displayedDisplayKeys = emptyList()
        displayedInlineSliderKeys = emptySet()
        activeSessionSinceMs = 0L
        stickyKnownGroups.clear()
        stickyKnownSpeakers.clear()
        stickyKnownDisplays.clear()
        pendingPostConnectAdds.clear()
        cachedActiveById.clear()
        cachedAvailableById.clear()
        cachedMemberVolumeByKey.clear()
        localErrorNotice = null
    }

    private fun seedStickyEntriesFromRoutingCache() {
        val cached = PhoneCastRouting.currentOrNull()?.cachedDiscoveredRoutes().orEmpty()
        cached.forEach { rec ->
            if (PhoneCastSpeakerState.isEphemeralDynamicGroupName(rec.name)) return@forEach
            val avail = PhoneCastSpeakerState.AvailableSpeaker(
                id = rec.id,
                name = rec.name,
                kind = rec.kind,
                canAddToGroup = false,
                subtitle = rec.subtitle,
                aliases = rec.aliases
            )
            rec.subtitle?.let { rememberedSubtitles[rec.canonicalKey] = it }
            val entry = UnifiedEntry(
                canonicalKey = rec.canonicalKey,
                id = rec.id,
                name = rec.name,
                kind = rec.kind,
                subtitle = rec.subtitle,
                activeSpeaker = null,
                availableSpeaker = avail
            )
            when (rec.kind) {
                PhoneCastSpeakerState.SpeakerKind.GROUP -> stickyKnownGroups[rec.canonicalKey] = entry
                PhoneCastSpeakerState.SpeakerKind.SPEAKER -> stickyKnownSpeakers[rec.canonicalKey] = entry
                PhoneCastSpeakerState.SpeakerKind.DISPLAY -> stickyKnownDisplays[rec.canonicalKey] = entry
            }
        }
    }

    private fun startRouteObservers() {
        if (PhoneCastRouting.currentOrNull() != null) return
        runCatching {
            val router = MediaRouter.getInstance(context)
            fallbackAxRouter = router
            val selector = resolvedRouteSelector() ?: MediaRouteSelector.EMPTY
            val cb = object : MediaRouter.Callback() {
                override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
                    rebindAndRefresh()
                    checkConnectReadiness()
                }
            }
            fallbackAxCallback = cb
            router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        }
    }

    private fun stopFallbackRouteObservers() {
        runCatching {
            val router = fallbackAxRouter
            val cb = fallbackAxCallback
            if (router != null && cb != null) router.removeCallback(cb)
        }
        fallbackAxRouter = null
        fallbackAxCallback = null
    }

    private fun resolvedRouteSelector(): MediaRouteSelector? = runCatching {
        selectorProvider()?.takeUnless { it.isEmpty }
            ?: CastContext.getSharedInstance(context).mergedSelector
    }.getOrNull()

    private fun detachListeners() {
        try { cast?.removeCastListener(volumeListener) }
        catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver listener detach failed", error)
        }
        try { client?.unregisterCallback(mediaListener) }
        catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Media listener detach failed", error)
        }
    }

    internal fun rebindCurrentSession() {
        try {
            val currentSession = CastContext.getSharedInstance(context).sessionManager.currentCastSession
            val currentClient = currentSession?.remoteMediaClient
            if (currentSession === cast && currentClient === client) return
            invalidateGroupVolumeGesture()
            invalidateMemberVolumeGestures()
            detachListeners()
            cast = currentSession
            client = currentClient
            if (currentSession != null && currentClient != null && currentClient.mediaStatus != null) {
                statusConfirmedSession = currentSession
                statusConfirmedClient = currentClient
            } else {
                statusConfirmedSession = null
                statusConfirmedClient = null
            }
            cast?.addCastListener(volumeListener)
            client?.registerCallback(mediaListener)
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver listeners unavailable", error)
        }
    }

    internal fun rebindAndRefresh() {
        rebindCurrentSession()
        refresh()
    }

    private fun ownedReceiver(): CastSession? {
        val bound = cast ?: return null
        val remote = client ?: return null
        return try {
            val state = remote.mediaStatus?.playerState
            val controller = runCatching { PhoneCastRouting.currentOrNull()?.controller }.getOrNull()
            val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
                runCatching { controller?.isOwnedRemoteMedia(remote) == true }.getOrDefault(false)
            val statusConfirmed = if (controller != null) {
                remote.mediaStatus != null ||
                    runCatching { controller.isSessionStatusConfirmed(bound, remote) }.getOrDefault(false)
            } else {
                (statusConfirmedSession === bound && statusConfirmedClient === remote) ||
                    remote.mediaStatus != null
            }
            val statusFailed =
                runCatching { controller?.isSessionStatusFailed(bound, remote) == true }.getOrDefault(false)
            val activeOwned = owns && state in listOf(
                MediaStatus.PLAYER_STATE_PLAYING,
                MediaStatus.PLAYER_STATE_PAUSED,
                MediaStatus.PLAYER_STATE_BUFFERING,
                MediaStatus.PLAYER_STATE_LOADING
            )
            val idleOwned = (owns && state == MediaStatus.PLAYER_STATE_IDLE) ||
                (statusConfirmed && !statusFailed && remote.mediaInfo == null && !remote.hasMediaSession())
            bound.takeIf {
                it.isConnected && it === CastContext.getSharedInstance(context)
                    .sessionManager.currentCastSession && it.remoteMediaClient === remote &&
                    (activeOwned || idleOwned) &&
                    it.volume.isFinite()
            }
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver state unavailable", error)
            null
        }
    }

    private fun canStopSession(): Boolean {
        if (ownedReceiver() != null) return true
        val bound = cast ?: return false
        val remote = client ?: return false
        return try {
            val statusConfirmed =
                (statusConfirmedSession === bound && statusConfirmedClient === remote) ||
                remote.mediaStatus != null ||
                runCatching {
                    PhoneCastRouting.currentOrNull()?.controller
                        ?.isSessionStatusConfirmed(bound, remote) == true
                }.getOrDefault(false)
            val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
                runCatching { PhoneCastRouting.currentOrNull()?.controller?.isOwnedRemoteMedia(remote) == true }
                    .getOrDefault(false)
            bound.isConnected &&
                bound === CastContext.getSharedInstance(context).sessionManager.currentCastSession &&
                bound.remoteMediaClient === remote &&
                (owns || (statusConfirmed && remote.mediaInfo == null && !remote.hasMediaSession()))
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun canDisconnectUnownedSession(): Boolean {
        val bound = cast ?: return false
        val remote = client ?: return false
        return try {
            if (!bound.isConnected ||
                bound !== CastContext.getSharedInstance(context).sessionManager.currentCastSession ||
                bound.remoteMediaClient !== remote
            ) return false
            val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
                runCatching { PhoneCastRouting.currentOrNull()?.controller?.isOwnedRemoteMedia(remote) == true }
                    .getOrDefault(false)
            if (owns) return false
            val foreignMedia = remote.mediaInfo != null
            val statusFailed = runCatching {
                PhoneCastRouting.currentOrNull()?.controller
                    ?.isSessionStatusFailed(bound, remote) == true
            }.getOrDefault(false)
            foreignMedia || statusFailed
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun hasConnectedCastSession(): Boolean =
        runCatching { cast?.isConnected == true }.getOrDefault(false) || snapshotOverrideForTest != null

    private fun discoverIdleRoutes(): List<PhoneCastSpeakerState.AvailableSpeaker> {
        routesOverrideForTest?.let { return it() }
        val discovered = mutableListOf<PhoneCastSpeakerState.AvailableSpeaker>()
        val seenKeys = linkedSetOf<String>()
        runCatching {
            val router = fallbackAxRouter ?: MediaRouter.getInstance(context)
            val selector = resolvedRouteSelector() ?: return@runCatching
            router.routes.forEach { route ->
                if (route.isDefault || !route.isEnabled) return@forEach
                if (!route.matchesSelector(selector)) return@forEach
                val record = PhoneCastRouting.axRouteToRecord(route)
                if (PhoneCastSpeakerState.isEphemeralDynamicGroupRoute(record)) return@forEach
                val key = PhoneCastSpeakerState.canonicalKey(record.id)
                if (!seenKeys.add(key)) return@forEach
                record.subtitle?.let { rememberedSubtitles[key] = it }
                PhoneCastRouting.currentOrNull()?.rememberDiscoveredRoute(
                    id = record.id,
                    name = record.name,
                    kind = record.kind,
                    subtitle = record.subtitle,
                    aliases = record.aliases
                )
                discovered.add(
                    PhoneCastSpeakerState.AvailableSpeaker(
                        id = record.id,
                        name = record.name,
                        kind = record.kind,
                        canAddToGroup = false,
                        subtitle = record.subtitle,
                        aliases = record.aliases
                    )
                )
            }
        }
        return discovered
    }

    private fun readDialogSnapshot(receiver: CastSession?, owned: Boolean): PhoneCastRouting.FullSpeakerSnapshot {
        snapshotOverrideForTest?.let { return it(receiver ?: cast, owned) }
        PhoneCastRouting.currentOrNull()?.let { routing ->
            return routing.readSpeakerSnapshot(explicitSession = receiver ?: cast, explicitOwned = owned)
        }
        val deviceId = runCatching { receiver?.castDevice?.deviceId ?: cast?.castDevice?.deviceId }.getOrNull()
        val deviceName = runCatching { receiver?.castDevice?.friendlyName ?: cast?.castDevice?.friendlyName }.getOrNull()
        val discoveredAx = mutableListOf<PhoneCastSpeakerState.RouteRecord>()
        var selectedAxId: String? = null
        runCatching {
            val router = fallbackAxRouter ?: MediaRouter.getInstance(context)
            val selector = resolvedRouteSelector() ?: return@runCatching
            val selected = router.selectedRoute
            if (!selected.isDefault && selected.matchesSelector(selector)) selectedAxId = selected.id
            router.routes.forEach { route ->
                if (!route.isDefault && route.isEnabled && route.matchesSelector(selector)) {
                    discoveredAx.add(PhoneCastRouting.axRouteToRecord(route, isSelected = route.id == selectedAxId))
                }
            }
        }
        val state = PhoneCastSpeakerState.build(
            selectedMr2 = emptyList(),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = discoveredAx,
            selectedAxId = selectedAxId,
            fallbackActiveName = deviceName,
            fallbackActiveId = deviceId
        )
        return PhoneCastRouting.FullSpeakerSnapshot(
            owned = owned,
            session = receiver ?: cast,
            controllerId = null,
            state = state,
            selectableMr2Count = 0,
            deselectableMr2Count = 0,
            axDiscoveredCount = discoveredAx.size
        )
    }

    internal fun refresh() {
        onBeforeRefresh?.invoke()
        // Suppress implicit Android focus-jump auto-scrolling during every UI update pass
        // (e.g. when tapping a speaker toggles isEnabled=false); explicit DPAD/TalkBack
        // scrolling resumes cleanly once layout finishes.
        scrollView?.beginReconcileFocusSuppression()
        val receiver = ownedReceiver()
        val owned = receiver != null
        val routing = PhoneCastRouting.currentOrNull()
        val coordinator = routing?.speakerCoordinator
        val hasCast = hasConnectedCastSession()
        val isCastingUi = hasCast && (owned || canStopSession() || canDisconnectUnownedSession() || snapshotOverrideForTest != null)

        if (isCastingUi && lastCastingVisualMode != true) {
            activeSessionSinceMs = SystemClock.elapsedRealtime()
        } else if (!isCastingUi) {
            activeSessionSinceMs = 0L
        }
        lastCastingVisualMode = isCastingUi

        if (!owned) {
            invalidateGroupVolumeGesture()
            invalidateMemberVolumeGestures()
        }

        // Now Playing header (constant height across idle and active states)
        bindNowPlayingHeader(routing, owned, isCastingUi)

        // Master Volume bar stays constantly laid out so device rows below NEVER shift vertically!
        masterVolRow?.visibility = View.VISIBLE
        masterVolRow?.alpha = if (isCastingUi && owned) 1f else 0.45f
        slider?.isEnabled = isCastingUi && owned
        val full = if (isCastingUi) readDialogSnapshot(receiver, owned) else null
        val activeCount = full?.state?.activeSpeakers?.size ?: 0
        label?.text = when {
            !owned -> context.getString(R.string.cast_speakers_volume_unavailable)
            activeCount <= 1 -> context.getString(R.string.cast_speakers_volume_single)
            else -> context.getString(R.string.cast_speakers_volume_group)
        }
        if (isCastingUi && receiver != null) {
            try {
                val vol = if (receiver.isMute) 0 else (receiver.volume * 50).roundToInt().coerceIn(0, 50)
                val sameDrag = groupTouchInProgress && !groupTouchInvalidated &&
                    groupDragSession === receiver && groupDragClient === client
                val sameSettle = SystemClock.elapsedRealtime() < groupVolumeSettleUntilMs &&
                    groupSettleSession === receiver && groupSettleClient === client
                val settling = sameDrag || sameSettle
                if (!settling) {
                    slider?.progress = vol
                    volumePct?.text = "${vol * 2}%"
                } else {
                    volumePct?.text = "${groupVolumeOptimisticValue * 2}%"
                }
            } catch (error: RuntimeException) {
                slider?.isEnabled = false
                android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume unavailable", error)
            }
        } else {
            slider?.progress = 0
            volumePct?.text = "—"
        }

        // Operation / error banner (only shown for BulkAdding Cancel or errors so single taps never jump header height)
        renderOperationBanner(coordinator)

        // Calm Bottom Footer (always same height: quiet Done when idle -> Stop Casting when casting)
        val canStop = canStopSession()
        val canDisconnectOwned = owned && runCatching {
            MediaRouter.getInstance(context).selectedRoute
                ?.mediaRouteDescriptor?.canDisconnectAndKeepPlaying() == true
        }.getOrDefault(false)
        val canDisconnect = canDisconnectOwned || (!owned && !canStop && canDisconnectUnownedSession())
        val showCastFooter = isCastingUi && (canStop || canDisconnect || hasCast)
        footerDivider?.visibility = View.VISIBLE
        footerWrap?.visibility = View.VISIBLE
        idleDoneBtn?.visibility = if (showCastFooter) View.GONE else View.VISIBLE
        disconnectBtn?.apply {
            visibility = if (showCastFooter && canDisconnect) View.VISIBLE else View.GONE
            isEnabled = showCastFooter && canDisconnect
        }
        stopCastingBtn?.apply {
            visibility = if (showCastFooter) View.VISIBLE else View.GONE
            isEnabled = showCastFooter && canStop
            alpha = if (canStop) 1f else 0.4f
        }

        // Unified SPEAKERS + GROUPS + DISPLAYS lists
        if (full != null) {
            refreshUnifiedActive(receiver, owned, full, coordinator)
        } else {
            refreshUnifiedIdle(routing)
        }
        scrollView?.finishReconcilePass()
    }

    private fun bindNowPlayingHeader(routing: PhoneCastRouting?, owned: Boolean, isCastingUi: Boolean) {
        val payload = routing?.nowPlayingSummary()
        val fallbackTitle = client?.mediaInfo?.metadata
            ?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
        val liveSession = LivePlaybackHub.snapshot()
        val station = routing?.currentStationForDisplay()
        val localTrack = liveSession.announcement
        val displayTitle = payload?.title?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
            ?: localTrack?.trackTitle?.takeIf { it.isNotBlank() }
            ?: station?.title
            ?: context.getString(R.string.app_name)
        nowTitle?.text = displayTitle

        val subParts = if (payload != null) {
            listOfNotNull(
                payload.artist?.takeIf { it.isNotBlank() },
                payload.stationName.takeIf { it.isNotBlank() && it != displayTitle },
                payload.streamQuality?.takeIf { it.isNotBlank() }
            )
        } else {
            listOfNotNull(
                localTrack?.performer?.takeIf { it.isNotBlank() },
                station?.title?.takeIf { it.isNotBlank() && it != displayTitle }
            )
        }
        nowSubtitle?.text = if (subParts.isEmpty()) " " else subParts.joinToString(" · ")
        nowSubtitle?.visibility = View.VISIBLE

        // Bind artwork thumbnail with our FramedArtworkDrawable + gentle CrossfadeArtworkDrawable
        val artView = nowArtView
        val scope = artworkScope
        if (artView != null && scope != null) {
            val prefs = AppPreferences(context)
            val onlineArt = prefs.onlineArtworkEnabled
            val trackUri = payload?.artworkUrl?.takeIf { onlineArt && !payload.artworkExplicitlyCleared && it.isNotBlank() }
                ?.let(Uri::parse)
                ?: liveSession.artworkUri?.takeIf { onlineArt && it.isNotBlank() }?.let(Uri::parse)
            val stationUri = station?.let {
                SessionMetadataComposer(context, prefs).phoneStationArtworkUri(context, prefs, it)
            }
            val fallbackName = station?.title ?: displayTitle
            val isTransientGenericFallback = trackUri == null && stationUri == null &&
                station == null && lastArtworkSignature != null
            val sig = "$trackUri|$stationUri|$fallbackName|$onlineArt"
            if (!isTransientGenericFallback && sig != lastArtworkSignature) {
                lastArtworkSignature = sig
                BitmapArtworkLoader.into(
                    scope = scope,
                    request = BitmapArtworkLoader.ArtworkRequest(
                        primary = trackUri,
                        fallback = stationUri,
                        placeholderResId = R.drawable.station_artwork_fallback,
                        animate = prefs.artworkTransitionsEnabled && (trackUri != null || stationUri != null),
                        fallbackDrawable = PhoneStationArtwork(fallbackName),
                        showFallbackWhileLoading = true
                    ),
                    target = artView
                )
            }
        }

        val isPlayingNow = if (isCastingUi) {
            routing?.controller?.isRemotePlaying()
                ?: (client?.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING)
        } else {
            routing?.isLocalPlaying() == true
        }
        val transportEnabled = if (isCastingUi) {
            owned || canStopSession() || routing?.controller?.hasOwnableCastSession() == true
        } else {
            routing != null && station != null
        }
        transportBtn?.apply {
            isEnabled = transportEnabled
            alpha = if (transportEnabled) 1f else 0.4f
            setImageResource(if (isPlayingNow) R.drawable.ic_transport_pause else R.drawable.ic_transport_play)
            contentDescription = context.getString(
                if (isPlayingNow) R.string.cast_speakers_pause else R.string.cast_speakers_play
            )
        }
    }

    private fun handleTransportTap() {
        val routing = PhoneCastRouting.currentOrNull() ?: return
        if (hasConnectedCastSession()) {
            if (ownedReceiver() != null || canStopSession() || routing.controller.hasOwnableCastSession()) {
                routing.controller.toggleRemotePlayback()
                refresh()
            }
        } else {
            routing.toggleLocalPlayback()
            refresh()
        }
    }

    private fun handleThisPhoneTap() {
        if (!hasConnectedCastSession()) return
        val routing = PhoneCastRouting.currentOrNull()
        val hasCastMediaToHandoff = ownedReceiver() != null && routing != null &&
            (routing.controller.isCasting() || routing.controller.pendingTargetStationId() != null)
        if (hasCastMediaToHandoff) {
            invalidateGroupVolumeGesture()
            cancelPendingMemberVolumes()
            if (routing?.playLocallyFromCast() == true) {
                localErrorNotice = null
                rebindAndRefresh()
            } else {
                localErrorNotice = context.getString(R.string.cast_speakers_err_handoff_failed)
                refresh()
            }
        } else if (canStopSession()) {
            invalidateGroupVolumeGesture()
            stopCastSession(dismissOnSuccess = false)
        }
    }

    private fun handleDisconnectTap() {
        if (ownedReceiver() != null || canDisconnectUnownedSession()) {
            cancelPendingMemberVolumes()
            val routing = PhoneCastRouting.currentOrNull()
            routing?.speakerCoordinator?.interruptForSupersedingAction()
            val endAction = {
                CastContext.getSharedInstance(context).sessionManager.endCurrentSession(false)
            }
            val ended = routing?.controller?.endCastSessionWithGuard(false, endAction)
                ?: runCatching(endAction).isSuccess
            if (ended) {
                onRequestDismiss()
            } else {
                localErrorNotice = context.getString(R.string.cast_speakers_err_disconnect_failed)
                refresh()
            }
        }
    }

    private fun handleStopCastingTap() {
        stopCastSession(dismissOnSuccess = true)
    }

    private fun stopCastSession(dismissOnSuccess: Boolean) {
        if (canStopSession()) {
            cancelPendingMemberVolumes()
            val routing = PhoneCastRouting.currentOrNull()
            routing?.speakerCoordinator?.interruptForSupersedingAction()
            val endAction = {
                CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true)
            }
            val ended = routing?.controller?.endCastSessionWithGuard(true, endAction)
                ?: runCatching(endAction).isSuccess
            if (ended) {
                localErrorNotice = null
                if (dismissOnSuccess) {
                    onRequestDismiss()
                } else {
                    rebindAndRefresh()
                }
            } else {
                localErrorNotice = context.getString(R.string.cast_speakers_err_stop_failed)
                refresh()
            }
        }
    }

    private fun renderOperationBanner(coordinator: PhoneCastSpeakerCoordinator?) {
        // Keep opBanner permanently GONE so the header height and ScrollView top Y NEVER jump.
        // BulkAdding progress and error notices render calmly in the fixed 1-line headerSubtitle.
        opBanner?.visibility = View.GONE
        opBannerSpinner?.visibility = View.GONE
        opBannerCancelWrap?.visibility = View.GONE
    }

    private fun refreshUnifiedIdle(routing: PhoneCastRouting?) {
        val all = discoverIdleRoutes()
        val groupMap = linkedMapOf<String, UnifiedEntry>()
        val speakerMap = linkedMapOf<String, UnifiedEntry>()
        val displayMap = linkedMapOf<String, UnifiedEntry>()
        all.forEach { avail ->
            val key = PhoneCastSpeakerState.canonicalKey(avail.id)
            val entry = UnifiedEntry(
                canonicalKey = key,
                id = avail.id,
                name = avail.name,
                kind = avail.kind,
                subtitle = avail.subtitle,
                activeSpeaker = null,
                availableSpeaker = avail
            )
            when (avail.kind) {
                PhoneCastSpeakerState.SpeakerKind.GROUP -> {
                    groupMap[key] = entry
                    stickyKnownGroups[key] = entry
                }
                PhoneCastSpeakerState.SpeakerKind.SPEAKER -> {
                    speakerMap[key] = entry
                    stickyKnownSpeakers[key] = entry
                }
                PhoneCastSpeakerState.SpeakerKind.DISPLAY -> {
                    displayMap[key] = entry
                    stickyKnownDisplays[key] = entry
                }
            }
        }
        // Keep previously seen groups, speakers, and displays anchored in place for the
        // sheet's lifetime so transient MediaRouter/mDNS drops never collapse/re-expand rows.
        if (routesOverrideForTest == null) {
            stickyKnownGroups.forEach { (k, v) -> if (k !in groupMap) groupMap[k] = v }
            stickyKnownSpeakers.forEach { (k, v) -> if (k !in speakerMap) speakerMap[k] = v }
            stickyKnownDisplays.forEach { (k, v) -> if (k !in displayMap) displayMap[k] = v }
        }
        val groups = groupMap.values.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))
        val speakers = speakerMap.values.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))
        val displays = displayMap.values.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))

        val targetGroupKeys = groups.map { it.canonicalKey }
        val targetSpeakerKeys = speakers.map { it.canonicalKey }
        val targetDisplayKeys = displays.map { it.canonicalKey }
        val targetInlineKeys = targetSpeakerKeys.toSet()
        val structureChanged = displayedSpeakerKeys != targetSpeakerKeys ||
            displayedGroupKeys != targetGroupKeys ||
            displayedDisplayKeys != targetDisplayKeys ||
            displayedInlineSliderKeys != targetInlineKeys
        val scrollAnchor = if (structureChanged) {
            captureScrollAnchor(
                targetSpeakerKeys.toSet(),
                targetGroupKeys.toSet(),
                targetDisplayKeys.toSet()
            )
        } else null

        // Header subtitle
        val coordinator = routing?.speakerCoordinator
        val isLocalHandoff = coordinator?.state is PhoneCastSpeakerCoordinator.OpState.LocalHandoff
        val notice = coordinator?.activeNotice()
        val noticeMsg = localErrorNotice ?: notice?.message
        val noticeIsError = localErrorNotice != null || notice?.isError == true
        val connName = connectingRouteName
        val showNoticeInHeader = !noticeMsg.isNullOrBlank() && connName.isNullOrBlank() && !isLocalHandoff
        headerSubtitle?.setTextColor(if (showNoticeInHeader && noticeIsError) SOFT_CORAL else PhoneUi.MUTED)
        headerSubtitle?.text = when {
            showNoticeInHeader -> noticeMsg!!
            !connName.isNullOrBlank() && connectRetryAttempt > 0 ->
                context.getString(R.string.cast_sheet_status_retrying)
            !connName.isNullOrBlank() ->
                context.getString(R.string.cast_chooser_connecting_status, connName)
            isLocalHandoff ->
                context.getString(R.string.cast_speakers_status_handoff)
            else -> context.getString(R.string.cast_speakers_this_phone)
        }

        // This Phone row = active output!
        val localPlaying = routing?.isLocalPlaying() == true
        thisPhoneIcon?.imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
        thisPhoneSub?.text = context.getString(
            when {
                isLocalHandoff -> R.string.cast_speakers_status_handoff
                localPlaying -> R.string.cast_sheet_this_phone_playing
                else -> R.string.cast_sheet_this_phone_ready
            }
        )
        thisPhoneIndicator?.apply {
            visibility = if (isLocalHandoff) View.GONE else View.VISIBLE
            state = AirPlayCheckCircle.State.SELECTED
        }
        thisPhoneSpinner?.visibility = if (isLocalHandoff) View.VISIBLE else View.GONE
        thisPhoneRow?.apply {
            isEnabled = false
            alpha = 1f
            contentDescription = "${context.getString(R.string.cast_speakers_this_phone)}, ${thisPhoneSub?.text}"
        }
        thisPhoneDivider?.visibility = if (speakers.isNotEmpty()) View.VISIBLE else View.GONE
        addAllWrap?.visibility = View.INVISIBLE

        groupsHeader?.visibility = if (groups.isNotEmpty()) View.VISIBLE else View.GONE
        groupsCard?.visibility = if (groups.isNotEmpty()) View.VISIBLE else View.GONE
        reconcileGroupEntries(
            container = groupsListContainer,
            holders = groupRowHolders,
            anchorCard = groupsCard,
            entries = groups,
            isActiveSession = false,
            owned = false,
            coordinator = null,
            coordinatorBusy = false,
            boundSession = null,
            boundClient = null
        )

        reconcileSpeakerEntries(
            entries = speakers,
            isActiveSession = false,
            owned = false,
            totalActive = 0,
            coordinator = null,
            coordinatorBusy = false,
            boundSession = null,
            boundClient = null,
            boundControllerId = null
        )

        displaysHeader?.visibility = if (displays.isNotEmpty()) View.VISIBLE else View.GONE
        displaysCard?.visibility = if (displays.isNotEmpty()) View.VISIBLE else View.GONE
        reconcileGroupEntries(
            container = displaysListContainer,
            holders = displayRowHolders,
            anchorCard = displaysCard,
            entries = displays,
            isActiveSession = false,
            owned = false,
            coordinator = null,
            coordinatorBusy = false,
            boundSession = null,
            boundClient = null
        )

        displayedGroupKeys = targetGroupKeys
        displayedSpeakerKeys = targetSpeakerKeys
        displayedDisplayKeys = targetDisplayKeys
        displayedInlineSliderKeys = targetInlineKeys

        searchingRow?.visibility = if (groups.isEmpty() && speakers.isEmpty() && displays.isEmpty()) View.VISIBLE else View.GONE
        emptyStateView?.visibility = View.GONE
        if (scrollAnchor != null) {
            restoreScrollAnchorOnPreDraw(scrollAnchor.first, scrollAnchor.second)
        }
    }

    internal fun applySpeakerSnapshotForTest(
        full: PhoneCastRouting.FullSpeakerSnapshot,
        coordinator: PhoneCastSpeakerCoordinator? = null
    ) {
        val receiver = ownedReceiver()
        refreshUnifiedActive(receiver, receiver != null, full, coordinator)
    }

    private fun refreshUnifiedActive(
        receiver: CastSession?,
        owned: Boolean,
        full: PhoneCastRouting.FullSpeakerSnapshot,
        coordinator: PhoneCastSpeakerCoordinator?
    ) {
        val rawSnapshot = full.state
        if (owned && full.controllerId != null && coordinator != null && pendingPostConnectAdds.isNotEmpty()) {
            val queued = pendingPostConnectAdds.toList()
            pendingPostConnectAdds.clear()
            val activeKeys = rawSnapshot.activeSpeakers.map { PhoneCastSpeakerState.canonicalKey(it.id) }.toSet()
            queued.forEach { (routeId, name) ->
                val key = PhoneCastSpeakerState.canonicalKey(routeId)
                if (key !in activeKeys && !coordinator.isRouteAdding(routeId)) {
                    coordinator.requestAddSpeaker(routeId, name)
                }
            }
        }

        val activeIdsRedacted = PhoneDiagnosticLog.redactIdList(rawSnapshot.activeSpeakers.map { it.id })
        val controllerRedacted = PhoneDiagnosticLog.redactIdentity(full.controllerId ?: "none")
        val axSelectedRedacted = PhoneDiagnosticLog.redactIdentity(full.selectedAxId ?: "none")
        val telemetry = "controller=$controllerRedacted active=${rawSnapshot.activeSpeakers.size} " +
            "activeIds=$activeIdsRedacted selectable=${full.selectableMr2Count} " +
            "deselectable=${full.deselectableMr2Count} add=${rawSnapshot.addableSpeakers.size} " +
            "switch=${rawSnapshot.switchableSpeakers.size} ax=${full.axDiscoveredCount} " +
            "axSelected=$axSelectedRedacted op=${coordinator?.statusSummaryForLog() ?: "none"}"
        if (telemetry != lastLoggedSpeakersSummary) {
            lastLoggedSpeakersSummary = telemetry
            PhoneDiagnosticLog.record("CastSpeakers", telemetry)
        }

        val visualOverride = coordinator?.pendingVisualOverride() ?: PhoneCastSpeakerCoordinator.PendingVisualOverride()
        val snapshot = stabilizeDisplaySnapshot(
            raw = rawSnapshot,
            override = visualOverride,
            cachedActive = cachedActiveById,
            cachedAvailable = cachedAvailableById,
            previousActiveOrder = displayedSpeakerKeys
        )
        snapshot.activeSpeakers.forEach {
            cachedActiveById[it.id] = it
            val key = PhoneCastSpeakerState.canonicalKey(it.id)
            it.subtitle?.let { sub -> rememberedSubtitles[key] = sub }
            val volMax = if (it.writableAxRouteId != null && it.writableVolumeMax > 0) {
                it.writableVolumeMax
            } else {
                it.volumeMax
            }
            if (it.volume != null && volMax > 0) {
                cachedMemberVolumeByKey[key] = it.volume to volMax
            }
        }
        snapshot.addableSpeakers.forEach {
            cachedAvailableById[it.id] = it
            it.subtitle?.let { sub -> rememberedSubtitles[PhoneCastSpeakerState.canonicalKey(it.id)] = sub }
        }

        // Header subtitle ("East Speaker", "East Speaker + 1", or calm single-op transition status)
        val primaryName = snapshot.activeSpeakers.firstOrNull()?.name
            ?: runCatching { cast?.castDevice?.friendlyName }.getOrNull()
            ?: context.getString(R.string.cast_speakers_title)
        val opState = coordinator?.state
        val notice = coordinator?.activeNotice()
        val noticeMsg = localErrorNotice ?: notice?.message
        val noticeIsError = localErrorNotice != null || notice?.isError == true
        val showNoticeInHeader = !noticeMsg.isNullOrBlank() && opState is PhoneCastSpeakerCoordinator.OpState.Idle
        headerSubtitle?.setTextColor(if (showNoticeInHeader && noticeIsError) SOFT_CORAL else PhoneUi.MUTED)
        headerSubtitle?.text = when {
            showNoticeInHeader -> noticeMsg!!
            opState is PhoneCastSpeakerCoordinator.OpState.BulkAdding -> {
                val shownIdx = (opState.completedCount + if (opState.inFlight != null) 1 else 0)
                    .coerceIn(1, opState.totalCount.coerceAtLeast(1))
                context.getString(
                    if (opState.cancelledRemaining) R.string.cast_speakers_status_cancelling_bulk
                    else R.string.cast_speakers_status_adding_bulk,
                    shownIdx,
                    opState.totalCount
                )
            }
            opState is PhoneCastSpeakerCoordinator.OpState.Switching ->
                context.getString(R.string.cast_speakers_status_switching, opState.name)
            opState is PhoneCastSpeakerCoordinator.OpState.Migrating ->
                if (opState.phase == PhoneCastSpeakerCoordinator.MigrationPhase.READDING_SURVIVORS) {
                    val idx = (opState.reconnectedSurvivors + 1).coerceAtMost(opState.totalSurvivors.coerceAtLeast(1))
                    context.getString(R.string.cast_speakers_status_reconnecting, idx, opState.totalSurvivors)
                } else {
                    context.getString(R.string.cast_speakers_status_moving, opState.targetName)
                }
            opState is PhoneCastSpeakerCoordinator.OpState.LocalHandoff ->
                context.getString(R.string.cast_speakers_status_handoff)
            else -> when {
                snapshot.activeSpeakers.size >= 2 -> context.getString(
                    R.string.cast_sheet_header_multi,
                    primaryName,
                    snapshot.activeSpeakers.size - 1
                )
                snapshot.activeSpeakers.size == 1 -> primaryName
                else -> context.getString(R.string.cast_speakers_this_phone)
            }
        }

        // This Phone row (unchecked circle while casting; spinner during LocalHandoff)
        val isLocalHandoff = coordinator?.state is PhoneCastSpeakerCoordinator.OpState.LocalHandoff
        thisPhoneIcon?.imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        thisPhoneSub?.text = context.getString(
            if (isLocalHandoff) R.string.cast_speakers_status_handoff
            else R.string.cast_sheet_this_phone_play_here
        )
        thisPhoneIndicator?.apply {
            visibility = if (isLocalHandoff) View.GONE else View.VISIBLE
            state = AirPlayCheckCircle.State.UNSELECTED
        }
        thisPhoneSpinner?.visibility = if (isLocalHandoff) View.VISIBLE else View.GONE
        val canTapPhone = (owned || canStopSession()) && !isLocalHandoff
        thisPhoneRow?.apply {
            isEnabled = canTapPhone
            alpha = if (canTapPhone) 1f else 0.5f
            contentDescription = "${context.getString(R.string.cast_speakers_action_play_here)} — ${context.getString(R.string.cast_speakers_this_phone_subtitle)}"
        }

        // Partition into GROUPS (first at top!), unified SPEAKERS, and DISPLAYS (below)
        val groupEntriesMap = linkedMapOf<String, UnifiedEntry>()
        val speakerEntriesMap = linkedMapOf<String, UnifiedEntry>()
        val displayEntriesMap = linkedMapOf<String, UnifiedEntry>()

        snapshot.activeSpeakers.forEach { sp ->
            val key = PhoneCastSpeakerState.canonicalKey(sp.id)
            val sub = sp.subtitle ?: rememberedSubtitles[key]
            val entry = UnifiedEntry(
                canonicalKey = key,
                id = sp.id,
                name = sp.name,
                kind = sp.kind,
                subtitle = sub,
                activeSpeaker = sp,
                availableSpeaker = null
            )
            when {
                sp.kind == PhoneCastSpeakerState.SpeakerKind.SPEAKER || snapshot.activeSpeakers.size > 1 ->
                    speakerEntriesMap[key] = entry
                sp.kind == PhoneCastSpeakerState.SpeakerKind.GROUP ->
                    groupEntriesMap[key] = entry
                else ->
                    displayEntriesMap[key] = entry
            }
        }
        snapshot.addableSpeakers.forEach { avail ->
            val key = PhoneCastSpeakerState.canonicalKey(avail.id)
            if (key !in speakerEntriesMap && key !in groupEntriesMap && key !in displayEntriesMap) {
                speakerEntriesMap[key] = UnifiedEntry(
                    canonicalKey = key,
                    id = avail.id,
                    name = avail.name,
                    kind = avail.kind,
                    subtitle = avail.subtitle ?: rememberedSubtitles[key],
                    activeSpeaker = null,
                    availableSpeaker = avail
                )
            }
        }
        snapshot.switchableSpeakers.forEach { sw ->
            val key = PhoneCastSpeakerState.canonicalKey(sw.id)
            if (key !in speakerEntriesMap && key !in groupEntriesMap && key !in displayEntriesMap) {
                val entry = UnifiedEntry(
                    canonicalKey = key,
                    id = sw.id,
                    name = sw.name,
                    kind = sw.kind,
                    subtitle = sw.subtitle ?: rememberedSubtitles[key],
                    activeSpeaker = null,
                    availableSpeaker = sw
                )
                when (sw.kind) {
                    PhoneCastSpeakerState.SpeakerKind.GROUP -> {
                        if (!sw.name.contains(" + ") && (coordinator?.isBusy() != true || key in stickyKnownGroups)) {
                            groupEntriesMap[key] = entry
                        }
                    }
                    PhoneCastSpeakerState.SpeakerKind.SPEAKER -> speakerEntriesMap[key] = entry
                    PhoneCastSpeakerState.SpeakerKind.DISPLAY -> displayEntriesMap[key] = entry
                }
            }
        }

        val coordinatorBusy = coordinator?.isBusy() == true
        // Preserve the selected speaker group row in GROUPS even when MR2 expands its
        // individual member speakers into SPEAKERS, so GROUPS never shrinks/jumps!
        if (snapshotOverrideForTest == null) {
            val selectedAxKey = full.selectedAxId?.let(PhoneCastSpeakerState::canonicalKey)
            if (selectedAxKey != null && selectedAxKey !in groupEntriesMap) {
                val matchedGroup = stickyKnownGroups[selectedAxKey] ?: runCatching {
                    val router = fallbackAxRouter ?: MediaRouter.getInstance(context)
                    val sel = router.selectedRoute
                    if (!sel.isDefault && PhoneCastSpeakerState.canonicalKey(sel.id) == selectedAxKey) {
                        val rec = PhoneCastRouting.axRouteToRecord(sel, isSelected = true)
                        if (rec.kind == PhoneCastSpeakerState.SpeakerKind.GROUP &&
                            !PhoneCastSpeakerState.isEphemeralDynamicGroupRoute(rec)
                        ) {
                            UnifiedEntry(
                                canonicalKey = selectedAxKey,
                                id = rec.id,
                                name = rec.name,
                                kind = rec.kind,
                                subtitle = rec.subtitle,
                                activeSpeaker = null,
                                availableSpeaker = null
                            )
                        } else null
                    } else null
                }.getOrNull()
                val alreadyListedElsewhere = matchedGroup != null && (
                    matchedGroup.canonicalKey in speakerEntriesMap ||
                        matchedGroup.canonicalKey in displayEntriesMap ||
                        speakerEntriesMap.values.any { it.name.equals(matchedGroup.name, ignoreCase = true) }
                    )
                if (matchedGroup != null && !alreadyListedElsewhere) {
                    val activeGroup = PhoneCastSpeakerState.ActiveSpeaker(
                        id = matchedGroup.id,
                        name = matchedGroup.name,
                        kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                        canDeselect = false,
                        volume = null,
                        volumeMax = 0,
                        subtitle = matchedGroup.subtitle
                    )
                    groupEntriesMap[selectedAxKey] = matchedGroup.copy(
                        activeSpeaker = activeGroup,
                        availableSpeaker = null
                    )
                }
            }
            groupEntriesMap.forEach { (k, v) ->
                if (!PhoneCastSpeakerState.isEphemeralDynamicGroupName(v.name)) {
                    val cachedAvail = v.availableSpeaker
                        ?: stickyKnownGroups[k]?.availableSpeaker
                        ?: PhoneCastSpeakerState.AvailableSpeaker(
                            id = v.id,
                            name = v.name,
                            kind = v.kind,
                            canAddToGroup = false,
                            subtitle = v.subtitle,
                            aliases = v.activeSpeaker?.aliases ?: PhoneCastSpeakerState.normalizedAliases(v.id)
                        )
                    stickyKnownGroups[k] = v.copy(activeSpeaker = null, availableSpeaker = cachedAvail)
                }
            }
            speakerEntriesMap.forEach { (k, v) ->
                stickyKnownSpeakers[k] = v.copy(activeSpeaker = null, availableSpeaker = v.availableSpeaker ?: stickyKnownSpeakers[k]?.availableSpeaker)
            }
            displayEntriesMap.forEach { (k, v) ->
                val cachedAvail = v.availableSpeaker
                    ?: stickyKnownDisplays[k]?.availableSpeaker
                    ?: PhoneCastSpeakerState.AvailableSpeaker(
                        id = v.id,
                        name = v.name,
                        kind = v.kind,
                        canAddToGroup = false,
                        subtitle = v.subtitle,
                        aliases = v.activeSpeaker?.aliases ?: PhoneCastSpeakerState.normalizedAliases(v.id)
                    )
                stickyKnownDisplays[k] = v.copy(activeSpeaker = null, availableSpeaker = cachedAvail)
            }

            // Keep every discovered group, speaker, and display anchored for the whole sheet
            // lifetime so GMS route purges during dynamic group creation never shift the list!
            stickyKnownGroups.forEach { (k, v) ->
                if (k !in groupEntriesMap && k !in speakerEntriesMap && k !in displayEntriesMap) {
                    groupEntriesMap[k] = v.copy(activeSpeaker = null)
                }
            }
            stickyKnownSpeakers.forEach { (k, v) ->
                if (k !in speakerEntriesMap && k !in groupEntriesMap && k !in displayEntriesMap) {
                    speakerEntriesMap[k] = v.copy(activeSpeaker = null, availableSpeaker = null)
                }
            }
            stickyKnownDisplays.forEach { (k, v) ->
                if (k !in displayEntriesMap && k !in groupEntriesMap && k !in speakerEntriesMap) {
                    displayEntriesMap[k] = v.copy(activeSpeaker = null)
                }
            }
        }

        val sortedGroups = groupEntriesMap.values
            .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))
        val sortedSpeakers = speakerEntriesMap.values
            .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))
        val sortedDisplays = displayEntriesMap.values
            .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.canonicalKey }))

        val targetGroupKeys = sortedGroups.map { it.canonicalKey }
        val targetSpeakerKeys = sortedSpeakers.map { it.canonicalKey }
        val targetDisplayKeys = sortedDisplays.map { it.canonicalKey }
        val targetInlineKeys = targetSpeakerKeys.toSet()
        val structureChanged = displayedSpeakerKeys != targetSpeakerKeys ||
            displayedGroupKeys != targetGroupKeys ||
            displayedDisplayKeys != targetDisplayKeys ||
            displayedInlineSliderKeys != targetInlineKeys
        val scrollAnchor = if (structureChanged) {
            captureScrollAnchor(
                targetSpeakerKeys.toSet(),
                targetGroupKeys.toSet(),
                targetDisplayKeys.toSet()
            )
        } else null

        val remainingAddableCount = snapshot.addableSpeakers.count { coordinator?.isRouteAdding(it.id) != true }
        val showAddAll = owned && remainingAddableCount >= 2 && full.controllerId != null &&
            (!coordinatorBusy || coordinator?.canQueueAddWhileBusy() == true)
        addAllWrap?.visibility = if (showAddAll) View.VISIBLE else View.INVISIBLE
        addAllWrap?.contentDescription = context.getString(R.string.cast_speakers_add_all_desc, remainingAddableCount)
        addAllText?.text = context.getString(R.string.cast_sheet_add_all)

        thisPhoneDivider?.visibility = if (sortedSpeakers.isNotEmpty()) View.VISIBLE else View.GONE

        if (structureChanged) {
            PhoneCastVerboseLog.log(
                "Dialog",
                "refreshActive structureChanged scrollY=${scrollView?.scrollY} owned=$owned active=${snapshot.activeSpeakers.size} " +
                    "groups=[${sortedGroups.joinToString(",") { it.name }}] " +
                    "speakers=[${sortedSpeakers.joinToString(",") { "${it.name}${if (it.activeSpeaker != null) "*" else ""}" }}] " +
                    "sliders=$targetInlineKeys anchor=${scrollAnchor?.first?.javaClass?.simpleName}@${scrollAnchor?.second}"
            )
            scrollView?.beginReconcileFocusSuppression()
        }

        groupsHeader?.visibility = if (sortedGroups.isNotEmpty()) View.VISIBLE else View.GONE
        groupsCard?.visibility = if (sortedGroups.isNotEmpty()) View.VISIBLE else View.GONE
        reconcileGroupEntries(
            container = groupsListContainer,
            holders = groupRowHolders,
            anchorCard = groupsCard,
            entries = sortedGroups,
            isActiveSession = true,
            owned = owned,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = receiver,
            boundClient = if (owned) client else null
        )

        reconcileSpeakerEntries(
            entries = sortedSpeakers,
            isActiveSession = true,
            owned = owned,
            totalActive = snapshot.activeSpeakers.size,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = receiver,
            boundClient = if (owned) client else null,
            boundControllerId = full.controllerId
        )

        displaysHeader?.visibility = if (sortedDisplays.isNotEmpty()) View.VISIBLE else View.GONE
        displaysCard?.visibility = if (sortedDisplays.isNotEmpty()) View.VISIBLE else View.GONE
        reconcileGroupEntries(
            container = displaysListContainer,
            holders = displayRowHolders,
            anchorCard = displaysCard,
            entries = sortedDisplays,
            isActiveSession = true,
            owned = owned,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = receiver,
            boundClient = if (owned) client else null
        )

        displayedSpeakerKeys = targetSpeakerKeys
        displayedGroupKeys = targetGroupKeys
        displayedDisplayKeys = targetDisplayKeys
        displayedInlineSliderKeys = targetInlineKeys
        searchingRow?.visibility = View.GONE

        val routing = PhoneCastRouting.currentOrNull()
        val transitionInFlight = coordinator?.state is PhoneCastSpeakerCoordinator.OpState.Switching ||
            coordinator?.state is PhoneCastSpeakerCoordinator.OpState.Migrating ||
            coordinator?.state is PhoneCastSpeakerCoordinator.OpState.LocalHandoff
        emptyStateView?.apply {
            val msg = when {
                !owned && !canStopSession() && !transitionInFlight && connectingRouteId == null &&
                    routing?.controller?.hasOwnableCastSession() != true ->
                    context.getString(R.string.cast_speakers_session_ended)
                owned && sortedSpeakers.size <= 1 && sortedGroups.isEmpty() && sortedDisplays.isEmpty() ->
                    context.getString(R.string.cast_speakers_empty_none)
                else -> null
            }
            text = msg.orEmpty()
            visibility = if (msg == null) View.GONE else View.VISIBLE
        }

        if (structureChanged) {
            scrollView?.finishReconcilePass()
        }
        if (scrollAnchor != null) {
            restoreScrollAnchorOnPreDraw(scrollAnchor.first, scrollAnchor.second)
        }
    }

    private fun reconcileSpeakerEntries(
        entries: List<UnifiedEntry>,
        isActiveSession: Boolean,
        owned: Boolean,
        totalActive: Int,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val container = speakersListContainer ?: return
        val toKeep = entries.map { it.canonicalKey }.toSet()
        speakerRowHolders.keys.filter { it !in toKeep }.forEach { evictedKey ->
            speakerRowHolders.remove(evictedKey)?.let { holder ->
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
            }
            evictMemberDragByKey(evictedKey)
        }

        entries.forEachIndexed { idx, entry ->
            val holder = speakerRowHolders.getOrPut(entry.canonicalKey) { createSpeakerRowHolder(entry) }
            val currentIdx = container.indexOfChild(holder.root)
            if (currentIdx == -1) {
                container.addView(holder.root, idx.coerceAtMost(container.childCount), LinearLayout.LayoutParams(-1, -2))
            } else if (currentIdx != idx) {
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
                container.addView(holder.root, idx.coerceAtMost(container.childCount), LinearLayout.LayoutParams(-1, -2))
            }
            holder.divider.visibility = if (idx < entries.lastIndex) View.VISIBLE else View.GONE
            bindSpeakerRowHolder(
                holder = holder,
                entry = entry,
                isActiveSession = isActiveSession,
                owned = owned,
                totalActive = totalActive,
                coordinator = coordinator,
                coordinatorBusy = coordinatorBusy,
                boundSession = boundSession,
                boundClient = boundClient,
                boundControllerId = boundControllerId
            )
        }
    }

    private fun createSpeakerRowHolder(entry: UnifiedEntry): UnifiedSpeakerRowHolder {
        val accentColor = accent()
        val root = PhoneUi.column(context)

        val topRow = PhoneUi.row(context).apply {
            minimumHeight = dp(58)
            background = rippleSurface(ColorDrawable(Color.TRANSPARENT))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
        }
        val icon = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val labelCol = PhoneUi.column(context)
        val nameTv = PhoneUi.text(context, entry.name, 15f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12.5f, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        labelCol.addView(nameTv)
        labelCol.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })

        val indicator = AirPlayCheckCircle(context, accentColor).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
            visibility = View.GONE
        }
        val rightSlot = FrameLayout(context).apply {
            addView(indicator, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            addView(spinner, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }

        topRow.addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        topRow.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        topRow.addView(rightSlot, LinearLayout.LayoutParams(dp(28), dp(28)))
        root.addView(topRow)

        // Inline individual pill volume bar (always laid out so rows NEVER jump vertically when adding/removing!)
        val volRow = PhoneUi.row(context).apply {
            setPadding(dp(46), 0, dp(14), dp(8))
            visibility = View.VISIBLE
            alpha = 0.35f
        }
        val pctTv = PhoneUi.text(context, "—", 12f, muted = true).apply {
            gravity = Gravity.END
            minWidth = dp(38)
        }
        val seek = createAppleVolumeSeekBar(accentColor, heightDp = 6).apply {
            tag = "cast_member_volume_${entry.canonicalKey}"
            isEnabled = false
        }
        volRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
        volRow.addView(pctTv, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        root.addView(volRow)

        val div = insetDivider()
        root.addView(div)

        return UnifiedSpeakerRowHolder(
            canonicalKey = entry.canonicalKey,
            root = root,
            topRow = topRow,
            icon = icon,
            name = nameTv,
            subtitle = subTv,
            indicator = indicator,
            spinner = spinner,
            volRow = volRow,
            seekBar = seek,
            pct = pctTv,
            divider = div
        )
    }

    private fun bindSpeakerRowHolder(
        holder: UnifiedSpeakerRowHolder,
        entry: UnifiedEntry,
        isActiveSession: Boolean,
        owned: Boolean,
        totalActive: Int,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        holder.icon.setImageResource(iconForKind(entry.kind))
        holder.name.text = entry.name

        val isIdleConnecting = !isActiveSession && connectingRouteId != null &&
            PhoneCastSpeakerState.canonicalKey(connectingRouteId!!) == entry.canonicalKey
        val isQueuedPostConnect = !isActiveSession && connectingRouteId != null &&
            pendingPostConnectAdds.any { PhoneCastSpeakerState.canonicalKey(it.first) == entry.canonicalKey }
        val active = entry.activeSpeaker
        val avail = entry.availableSpeaker
        val isAdding = coordinator?.isRouteVisuallyPendingAdd(entry.id) == true || isQueuedPostConnect
        val isRemoving = coordinator?.isRouteRemoving(entry.id) == true
        val isMigrating = coordinator?.isRouteMigrating(entry.id) == true
        val isSwitching = coordinator?.isRouteSwitching(entry.id) == true
        val isRetrying = (isIdleConnecting && connectRetryAttempt > 0) ||
            coordinator?.isRouteRetrying(entry.id) == true
        val isPending = isIdleConnecting || isAdding || isRemoving || isMigrating || isSwitching

        val isSelected = active != null
        holder.icon.imageTintList = ColorStateList.valueOf(if (isSelected) PhoneUi.TEXT else PhoneUi.MUTED)

        // Clean calm subtitle (always 1 visible line so row height never changes on tap/status!)
        val defaultSubtitle = when (entry.kind) {
            PhoneCastSpeakerState.SpeakerKind.GROUP -> context.getString(R.string.cast_speakers_group_subtitle)
            PhoneCastSpeakerState.SpeakerKind.DISPLAY -> "Cast display"
            PhoneCastSpeakerState.SpeakerKind.SPEAKER -> "Cast speaker"
        }
        val subText = when {
            isRetrying -> context.getString(R.string.cast_sheet_status_retrying)
            isIdleConnecting -> context.getString(R.string.cast_sheet_status_connecting)
            isAdding -> context.getString(R.string.cast_speakers_action_adding)
            isRemoving -> context.getString(R.string.cast_speakers_action_removing)
            isMigrating -> context.getString(R.string.cast_speakers_action_moving)
            isSwitching -> context.getString(R.string.cast_speakers_action_switching)
            isSelected && totalActive == 1 -> entry.subtitle?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.cast_sheet_status_playing)
            else -> entry.subtitle?.takeIf { it.isNotBlank() } ?: defaultSubtitle
        }
        holder.subtitle.text = subText
        holder.subtitle.visibility = View.VISIBLE

        // Right-side AirPlay circle or inline spinner
        if (isPending) {
            holder.indicator.visibility = View.GONE
            holder.spinner.visibility = View.VISIBLE
        } else {
            holder.spinner.visibility = View.GONE
            holder.indicator.visibility = View.VISIBLE
            holder.indicator.state = when {
                isSelected && totalActive == 1 -> AirPlayCheckCircle.State.SELECTED_LOCKED
                isSelected -> AirPlayCheckCircle.State.SELECTED
                else -> AirPlayCheckCircle.State.UNSELECTED
            }
        }

        // Click handling & accessibility description
        if (!isActiveSession) {
            val busyIdle = connectingRouteId != null
            val canQueueDuringConnect = busyIdle && !isIdleConnecting && !isQueuedPostConnect &&
                entry.kind == PhoneCastSpeakerState.SpeakerKind.SPEAKER
            holder.topRow.tag = "cast_chooser_item_${entry.canonicalKey}"
            holder.topRow.isEnabled = !busyIdle || canQueueDuringConnect
            holder.topRow.alpha = if (busyIdle && !isIdleConnecting && !isQueuedPostConnect && !canQueueDuringConnect) 0.5f else 1f
            holder.topRow.contentDescription = if (canQueueDuringConnect) {
                context.getString(R.string.cast_speakers_add_desc, entry.name)
            } else {
                context.getString(R.string.cast_chooser_cast_desc, entry.name)
            }
            holder.topRow.setOnClickListener {
                if (connectingRouteId == null) {
                    pinInteractionAnchor(holder.root, speakersCard)
                    startInitialConnect(entry.id, entry.name)
                } else if (canQueueDuringConnect) {
                    pinInteractionAnchor(holder.root, speakersCard)
                    if (pendingPostConnectAdds.none { PhoneCastSpeakerState.canonicalKey(it.first) == entry.canonicalKey }) {
                        pendingPostConnectAdds.add(entry.id to entry.name)
                    }
                    refresh()
                }
            }
            bindInactiveMemberVolumeSlider(holder, entry.canonicalKey, entry.name)
            evictMemberDragByKey(entry.canonicalKey)
            return
        }

        if (active != null) {
            val canMigrate = !active.canDeselect &&
                totalActive >= 2 &&
                active.migrationTargetRouteId != null &&
                active.migrationTargetName != null
            val canToggleOff = owned && !coordinatorBusy && !isPending &&
                totalActive >= 2 && (active.canDeselect || canMigrate) &&
                (!active.canDeselect || boundControllerId != null)
            holder.topRow.tag = "cast_active_speaker_${entry.canonicalKey}"
            holder.topRow.isEnabled = canToggleOff
            holder.topRow.alpha = 1f
            holder.topRow.contentDescription = when {
                canMigrate -> context.getString(R.string.cast_speakers_move_off_desc, active.name, active.migrationTargetName)
                totalActive >= 2 && active.canDeselect -> context.getString(R.string.cast_speakers_remove_desc, active.name)
                else -> "${active.name}, ${context.getString(R.string.cast_speakers_badge_active)}"
            }
            holder.topRow.setOnClickListener {
                if (!canToggleOff) return@setOnClickListener
                if (verifyLiveMutationOwnership(boundSession, boundClient) == null) {
                    refresh()
                    return@setOnClickListener
                }
                pinInteractionAnchor(holder.root, speakersCard)
                localErrorNotice = null
                if (active.canDeselect) {
                    coordinator?.requestRemoveSpeaker(active.id, active.name)
                } else if (canMigrate) {
                    cancelPendingMemberVolumes()
                    coordinator?.requestMigrateOffSpeaker(active)
                }
                refresh()
            }
            bindMemberVolumeSlider(
                holder = holder,
                speaker = active,
                showSlider = totalActive >= 2,
                owned = owned,
                isMutating = isRemoving || isMigrating || isAdding,
                boundSession = boundSession,
                boundClient = boundClient,
                boundControllerId = boundControllerId
            )
        } else if (avail != null) {
            bindInactiveMemberVolumeSlider(holder, entry.canonicalKey, entry.name)
            evictMemberDragByKey(entry.canonicalKey)
            val canQueueAdd = coordinator?.canQueueAddWhileBusy() == true
            if (avail.canAddToGroup || (canQueueAdd && entry.kind == PhoneCastSpeakerState.SpeakerKind.SPEAKER && boundControllerId != null)) {
                val enabled = owned && boundControllerId != null && !isPending &&
                    (!coordinatorBusy || canQueueAdd)
                holder.topRow.tag = "cast_add_speaker_${entry.canonicalKey}"
                holder.topRow.contentDescription = context.getString(R.string.cast_speakers_add_desc, avail.name)
                holder.topRow.isEnabled = enabled
                holder.topRow.alpha = if (enabled || isPending || canQueueAdd) 1f else 0.5f
                holder.topRow.setOnClickListener {
                    if (verifyLiveMutationOwnership(boundSession, boundClient) != null &&
                        Build.VERSION.SDK_INT >= 30
                    ) {
                        pinInteractionAnchor(holder.root, speakersCard)
                        localErrorNotice = null
                        PhoneCastVerboseLog.log(
                            "Dialog",
                            "TAP addSpeaker name='${avail.name}' routeId=${avail.id} ctrlId=$boundControllerId scrollY=${scrollView?.scrollY}"
                        )
                        coordinator?.requestAddSpeaker(avail.id, avail.name)
                        refresh()
                    } else {
                        refresh()
                    }
                }
            } else {
                val enabled = owned && !coordinatorBusy && !isPending
                holder.topRow.tag = "cast_switch_speaker_${entry.canonicalKey}"
                holder.topRow.contentDescription = context.getString(R.string.cast_speakers_switch_desc, avail.name)
                holder.topRow.isEnabled = enabled
                holder.topRow.alpha = if (enabled || isPending || canQueueAdd) 1f else 0.5f
                holder.topRow.setOnClickListener {
                    if (verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                        pinInteractionAnchor(holder.root, speakersCard)
                        localErrorNotice = null
                        cancelPendingMemberVolumes()
                        requestSwitchOrIdleSelect(coordinator, avail.id, avail.name, avail.aliases)
                        refresh()
                    } else {
                        refresh()
                    }
                }
            }
        } else {
            // Transiently held sticky row while routes settle after connect/switch or during dynamic group add
            bindInactiveMemberVolumeSlider(holder, entry.canonicalKey, entry.name)
            evictMemberDragByKey(entry.canonicalKey)
            val canQueueSticky = owned && boundControllerId != null && !isPending &&
                entry.kind == PhoneCastSpeakerState.SpeakerKind.SPEAKER &&
                coordinator?.canQueueAddWhileBusy() == true
            if (canQueueSticky) {
                holder.topRow.tag = "cast_add_speaker_${entry.canonicalKey}"
                holder.topRow.contentDescription = context.getString(R.string.cast_speakers_add_desc, entry.name)
                holder.topRow.isEnabled = true
                holder.topRow.alpha = 1f
                holder.topRow.setOnClickListener {
                    if (verifyLiveMutationOwnership(boundSession, boundClient) != null &&
                        Build.VERSION.SDK_INT >= 30
                    ) {
                        pinInteractionAnchor(holder.root, speakersCard)
                        localErrorNotice = null
                        PhoneCastVerboseLog.log(
                            "Dialog",
                            "TAP addStickySpeaker name='${entry.name}' routeId=${entry.id} ctrlId=$boundControllerId scrollY=${scrollView?.scrollY}"
                        )
                        coordinator?.requestAddSpeaker(entry.id, entry.name)
                        refresh()
                    } else {
                        refresh()
                    }
                }
            } else {
                holder.topRow.tag = "cast_holding_speaker_${entry.canonicalKey}"
                holder.topRow.isEnabled = false
                holder.topRow.alpha = if (isPending || coordinator?.canQueueAddWhileBusy() == true) 1f else 0.5f
                holder.topRow.setOnClickListener(null)
            }
        }
    }

    private fun resolveDisplayMemberVolume(speaker: PhoneCastSpeakerState.ActiveSpeaker): Pair<Int, Int>? {
        val writableId = speaker.writableAxRouteId
        val liveMax = if (writableId != null && speaker.writableVolumeMax > 0) {
            speaker.writableVolumeMax
        } else {
            speaker.volumeMax
        }
        val liveVol = speaker.volume
        if (liveVol != null && liveMax > 0) return liveVol to liveMax
        if (snapshotOverrideForTest != null) return null
        val key = PhoneCastSpeakerState.canonicalKey(speaker.id)
        return cachedMemberVolumeByKey[key]
            ?: PhoneCastRouting.currentOrNull()?.cachedMemberVolume(speaker.id)
    }

    private fun bindInactiveMemberVolumeSlider(
        holder: UnifiedSpeakerRowHolder,
        canonicalKey: String,
        speakerName: String
    ) {
        holder.volRow.visibility = View.VISIBLE
        holder.volRow.alpha = 0.35f
        holder.seekBar.isEnabled = false
        holder.seekBar.alpha = 1f
        holder.seekBar.contentDescription = context.getString(R.string.cast_speakers_volume_member_desc, speakerName)
        val cached = cachedMemberVolumeByKey[canonicalKey]
        if (cached != null && cached.second > 0) {
            val clamped = cached.first.coerceIn(0, cached.second)
            if (holder.seekBar.max != cached.second) holder.seekBar.max = cached.second
            holder.seekBar.progress = clamped
            holder.pct.text = "${((clamped.toFloat() / cached.second) * 100f).roundToInt()}%"
        } else {
            if (holder.seekBar.max != 50) holder.seekBar.max = 50
            holder.seekBar.progress = 0
            holder.pct.text = "—"
        }
    }

    private fun bindMemberVolumeSlider(
        holder: UnifiedSpeakerRowHolder,
        speaker: PhoneCastSpeakerState.ActiveSpeaker,
        showSlider: Boolean,
        owned: Boolean,
        isMutating: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val speakerId = speaker.id
        val writableId = speaker.writableAxRouteId
        val resolvedVol = resolveDisplayMemberVolume(speaker)
        val volMax = resolvedVol?.second ?: 0
        val canShowSlider = showSlider && resolvedVol != null && volMax > 0
        holder.volRow.visibility = View.VISIBLE
        if (!canShowSlider) {
            boundMemberDragIdentities.remove(speakerId)
            if (speakerId in memberTouchInProgress) {
                activeMemberDrags.remove(speakerId)
                memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
            }
            holder.volRow.alpha = 0.35f
            holder.seekBar.isEnabled = false
            holder.seekBar.alpha = 1f
            holder.seekBar.contentDescription = context.getString(R.string.cast_speakers_volume_member_desc, speaker.name)
            if (resolvedVol != null && volMax > 0) {
                val clamped = resolvedVol.first.coerceIn(0, volMax)
                if (holder.seekBar.max != volMax) holder.seekBar.max = volMax
                holder.seekBar.progress = clamped
                holder.pct.text = "${((clamped.toFloat() / volMax) * 100f).roundToInt()}%"
            } else {
                if (holder.seekBar.max != 50) holder.seekBar.max = 50
                holder.seekBar.progress = 0
                holder.pct.text = "—"
            }
            return
        }

        if (holder.boundSeekSpeakerId != speakerId) {
            holder.boundSeekSpeakerId = speakerId
            holder.seekBar.setOnSeekBarChangeListener(createMemberVolumeListener(holder, speakerId))
        }

        val writableTarget = writableId?.takeIf { owned && speaker.writableVolumeMax > 0 && !isMutating }
        val writable = writableTarget != null
        val newIdentity = writableTarget?.let {
            ActiveMemberDrag(
                session = boundSession,
                client = boundClient,
                controllerId = boundControllerId,
                writableAxRouteId = it,
                volMax = volMax
            )
        }
        if (newIdentity != null) {
            boundMemberDragIdentities[speakerId] = newIdentity
        } else {
            boundMemberDragIdentities.remove(speakerId)
        }

        if (speakerId in memberTouchInProgress) {
            val liveDrag = activeMemberDrags[speakerId]
            val sameActiveDrag = liveDrag != null &&
                newIdentity != null &&
                liveDrag.session === newIdentity.session &&
                liveDrag.client === newIdentity.client &&
                liveDrag.controllerId == newIdentity.controllerId &&
                liveDrag.writableAxRouteId == newIdentity.writableAxRouteId &&
                liveDrag.volMax == newIdentity.volMax
            if (sameActiveDrag) return
            activeMemberDrags.remove(speakerId)
            memberSettleUntilMs.remove(speakerId)
            memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
        }

        val clamped = resolvedVol!!.first.coerceIn(0, volMax)
        if (holder.seekBar.max != volMax) holder.seekBar.max = volMax
        holder.volRow.alpha = if (writable) 1f else 0.35f
        holder.seekBar.isEnabled = writable
        holder.seekBar.alpha = 1f
        holder.seekBar.contentDescription = context.getString(R.string.cast_speakers_volume_member_desc, speaker.name)
        val isSettling = (speakerId in memberTouchInProgress && activeMemberDrags[speakerId] != null) ||
            SystemClock.elapsedRealtime() < (memberSettleUntilMs[speakerId] ?: 0L)
        if (!isSettling) {
            holder.seekBar.progress = clamped
            holder.pct.text = "${((clamped.toFloat() / volMax) * 100f).roundToInt()}%"
        }
    }

    private fun createMemberVolumeListener(
        holder: UnifiedSpeakerRowHolder,
        speakerId: String
    ): SeekBar.OnSeekBarChangeListener = object : SeekBar.OnSeekBarChangeListener {
        private var touchInProgress = false
        private var touchDrag: ActiveMemberDrag? = null
        private var touchEpoch = -1

        override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
            if (!fromUser) return
            val liveHolderMatch = speakerRowHolders[holder.canonicalKey]?.seekBar === view
            if (touchInProgress) {
                val drag = touchDrag
                val currentBound = boundMemberDragIdentities[speakerId]
                if (drag == null ||
                    !liveHolderMatch ||
                    touchEpoch != volumeAttachmentEpoch ||
                    currentBound != drag ||
                    verifyLiveMutationOwnership(drag.session, drag.client) == null
                ) {
                    touchDrag = null
                    activeMemberDrags.remove(speakerId)
                    memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
                    refresh()
                    return
                }
                holder.pct.text = "${((value.toFloat() / drag.volMax) * 100f).roundToInt()}%"
                scheduleCoalescedMemberVolume(
                    boundSession = drag.session,
                    boundClient = drag.client,
                    boundControllerId = drag.controllerId,
                    memberRouteId = speakerId,
                    writableAxRouteId = drag.writableAxRouteId,
                    value = value,
                    immediate = false
                )
            } else {
                if (!liveHolderMatch) return
                val bound = boundMemberDragIdentities[speakerId]
                if (bound == null || verifyLiveMutationOwnership(bound.session, bound.client) == null) {
                    refresh()
                    return
                }
                holder.pct.text = "${((value.toFloat() / bound.volMax) * 100f).roundToInt()}%"
                memberSettleUntilMs[speakerId] = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
                scheduleCoalescedMemberVolume(
                    boundSession = bound.session,
                    boundClient = bound.client,
                    boundControllerId = bound.controllerId,
                    memberRouteId = speakerId,
                    writableAxRouteId = bound.writableAxRouteId,
                    value = value,
                    immediate = true
                )
                mainHandler.postDelayed({
                    if (speakerId !in memberTouchInProgress) {
                        memberSettleUntilMs.remove(speakerId)
                        refresh()
                    }
                }, VOLUME_SETTLE_MS)
            }
        }

        override fun onStartTrackingTouch(view: SeekBar) {
            touchInProgress = true
            val bound = boundMemberDragIdentities[speakerId]
            if (speakerRowHolders[holder.canonicalKey]?.seekBar === view &&
                bound != null &&
                verifyLiveMutationOwnership(bound.session, bound.client) != null
            ) {
                touchDrag = bound
                touchEpoch = volumeAttachmentEpoch
                memberTouchInProgress.add(speakerId)
                activeMemberDrags[speakerId] = bound
            } else {
                touchDrag = null
                touchEpoch = -1
                activeMemberDrags.remove(speakerId)
                refresh()
            }
        }

        override fun onStopTrackingTouch(view: SeekBar) {
            val drag = touchDrag
            val epoch = touchEpoch
            touchInProgress = false
            touchDrag = null
            touchEpoch = -1
            memberTouchInProgress.remove(speakerId)
            activeMemberDrags.remove(speakerId)
            val liveHolderMatch = speakerRowHolders[holder.canonicalKey]?.seekBar === view
            if (drag == null ||
                !liveHolderMatch ||
                epoch != volumeAttachmentEpoch ||
                boundMemberDragIdentities[speakerId] != drag ||
                verifyLiveMutationOwnership(drag.session, drag.client) == null
            ) {
                memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
                refresh()
                return
            }
            memberSettleUntilMs[speakerId] = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
            scheduleCoalescedMemberVolume(
                boundSession = drag.session,
                boundClient = drag.client,
                boundControllerId = drag.controllerId,
                memberRouteId = speakerId,
                writableAxRouteId = drag.writableAxRouteId,
                value = view.progress,
                immediate = true
            )
            mainHandler.postDelayed({
                if (speakerId !in memberTouchInProgress) {
                    memberSettleUntilMs.remove(speakerId)
                    refresh()
                }
            }, VOLUME_SETTLE_MS)
        }
    }

    private fun reconcileGroupEntries(
        container: LinearLayout?,
        holders: MutableMap<String, UnifiedGroupRowHolder>,
        anchorCard: View?,
        entries: List<UnifiedEntry>,
        isActiveSession: Boolean,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?
    ) {
        val targetContainer = container ?: return
        val toKeep = entries.map { it.canonicalKey }.toSet()
        holders.keys.filter { it !in toKeep }.forEach { evictedKey ->
            holders.remove(evictedKey)?.let { holder ->
                if (holder.root.hasFocus()) holder.root.clearFocus()
                targetContainer.removeView(holder.root)
            }
        }

        entries.forEachIndexed { idx, entry ->
            val holder = holders.getOrPut(entry.canonicalKey) { createGroupRowHolder(entry) }
            val currentIdx = targetContainer.indexOfChild(holder.root)
            if (currentIdx == -1) {
                targetContainer.addView(holder.root, idx.coerceAtMost(targetContainer.childCount), LinearLayout.LayoutParams(-1, -2))
            } else if (currentIdx != idx) {
                if (holder.root.hasFocus()) holder.root.clearFocus()
                targetContainer.removeView(holder.root)
                targetContainer.addView(holder.root, idx.coerceAtMost(targetContainer.childCount), LinearLayout.LayoutParams(-1, -2))
            }
            holder.divider.visibility = if (idx < entries.lastIndex) View.VISIBLE else View.GONE
            bindGroupRowHolder(
                holder = holder,
                anchorCard = anchorCard,
                entry = entry,
                isActiveSession = isActiveSession,
                owned = owned,
                coordinator = coordinator,
                coordinatorBusy = coordinatorBusy,
                boundSession = boundSession,
                boundClient = boundClient
            )
        }
    }

    private fun createGroupRowHolder(entry: UnifiedEntry): UnifiedGroupRowHolder {
        val accentColor = accent()
        val root = PhoneUi.column(context)
        val row = PhoneUi.row(context).apply {
            minimumHeight = dp(56)
            background = rippleSurface(ColorDrawable(Color.TRANSPARENT))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
        }
        val icon = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val labelCol = PhoneUi.column(context)
        val nameTv = PhoneUi.text(context, entry.name, 15f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12.5f, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        labelCol.addView(nameTv)
        labelCol.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })

        val chevron = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_chevron_right)
            imageTintList = ColorStateList.valueOf(CHEVRON_MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val check = AirPlayCheckCircle(context, accentColor).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
            visibility = View.GONE
        }
        val rightSlot = FrameLayout(context).apply {
            addView(chevron, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            addView(check, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            addView(spinner, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }

        row.addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        row.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        row.addView(rightSlot, LinearLayout.LayoutParams(dp(28), dp(28)))
        root.addView(row)

        val div = insetDivider()
        root.addView(div)
        return UnifiedGroupRowHolder(entry.canonicalKey, root, row, icon, nameTv, subTv, chevron, check, spinner, div)
    }

    private fun bindGroupRowHolder(
        holder: UnifiedGroupRowHolder,
        anchorCard: View?,
        entry: UnifiedEntry,
        isActiveSession: Boolean,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?
    ) {
        holder.icon.setImageResource(iconForKind(entry.kind))
        holder.name.text = entry.name

        val isIdleConnecting = !isActiveSession && connectingRouteId != null &&
            PhoneCastSpeakerState.canonicalKey(connectingRouteId!!) == entry.canonicalKey
        val isSwitching = coordinator?.isRouteSwitching(entry.id) == true
        val isSelected = entry.activeSpeaker != null
        val isPending = isIdleConnecting || isSwitching
        val isRetrying = isIdleConnecting && connectRetryAttempt > 0

        holder.icon.imageTintList = ColorStateList.valueOf(if (isSelected) PhoneUi.TEXT else PhoneUi.MUTED)
        val defaultSubtitle = when (entry.kind) {
            PhoneCastSpeakerState.SpeakerKind.GROUP -> context.getString(R.string.cast_speakers_group_subtitle)
            PhoneCastSpeakerState.SpeakerKind.DISPLAY -> "Cast display"
            PhoneCastSpeakerState.SpeakerKind.SPEAKER -> "Cast speaker"
        }
        val subText = when {
            isRetrying -> context.getString(R.string.cast_sheet_status_retrying)
            isIdleConnecting -> context.getString(R.string.cast_sheet_status_connecting)
            isSwitching -> context.getString(R.string.cast_speakers_action_switching)
            isSelected -> entry.subtitle?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.cast_sheet_status_playing)
            else -> entry.subtitle?.takeIf { it.isNotBlank() } ?: defaultSubtitle
        }
        holder.subtitle.text = subText
        holder.subtitle.visibility = View.VISIBLE

        when {
            isPending -> {
                holder.chevron.visibility = View.GONE
                holder.check.visibility = View.GONE
                holder.spinner.visibility = View.VISIBLE
            }
            isSelected -> {
                holder.chevron.visibility = View.GONE
                holder.spinner.visibility = View.GONE
                holder.check.visibility = View.VISIBLE
                holder.check.state = AirPlayCheckCircle.State.SELECTED_LOCKED
            }
            else -> {
                holder.spinner.visibility = View.GONE
                holder.check.visibility = View.GONE
                holder.chevron.visibility = View.VISIBLE
            }
        }

        if (!isActiveSession) {
            val busyIdle = connectingRouteId != null
            holder.row.tag = "cast_chooser_item_${entry.canonicalKey}"
            holder.row.isEnabled = !busyIdle
            holder.row.alpha = if (busyIdle && !isIdleConnecting) 0.5f else 1f
            holder.row.contentDescription = context.getString(R.string.cast_chooser_cast_desc, entry.name)
            holder.row.setOnClickListener {
                if (connectingRouteId == null) {
                    pinInteractionAnchor(holder.root, anchorCard)
                    startInitialConnect(entry.id, entry.name)
                }
            }
        } else if (isSelected) {
            holder.row.tag = "cast_active_group_${entry.canonicalKey}"
            holder.row.isEnabled = false
            holder.row.alpha = 1f
            holder.row.contentDescription = "${entry.name}, ${context.getString(R.string.cast_speakers_badge_active)}"
            holder.row.setOnClickListener(null)
        } else {
            val avail = entry.availableSpeaker
            val enabled = owned && !coordinatorBusy && !isPending && avail != null
            holder.row.tag = "cast_switch_speaker_${entry.canonicalKey}"
            holder.row.isEnabled = enabled
            holder.row.alpha = if (enabled || isPending || coordinator?.canQueueAddWhileBusy() == true) 1f else 0.5f
            holder.row.contentDescription = context.getString(R.string.cast_speakers_switch_desc, entry.name)
            holder.row.setOnClickListener {
                if (avail != null && verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                    pinInteractionAnchor(holder.root, anchorCard)
                    localErrorNotice = null
                    cancelPendingMemberVolumes()
                    requestSwitchOrIdleSelect(coordinator, avail.id, avail.name, avail.aliases)
                    refresh()
                } else {
                    refresh()
                }
            }
        }
    }

    // Initial Cast connect with bounded automatic retries (no jarring dialog swap!)
    private fun startInitialConnect(routeId: String, name: String) {
        if (connectingRouteId != null) return
        PhoneCastRouting.currentOrNull()?.cancelPendingPostRestartCast("userSelectedCast")
        PhoneCastRouting.currentOrNull()?.speakerCoordinator?.interruptForSupersedingAction()
        PhoneCastVerboseLog.log("Dialog", "TAP initialConnect name='$name' routeId=$routeId scrollY=${scrollView?.scrollY}")
        if (handleStaleGmsCastModule(routeId, name)) return
        connectingRouteId = routeId
        connectingRouteName = name
        connectRetryAttempt = 0
        connectAwaitingRetry = false
        connectedSinceMs = 0L
        notifiedConnectedForCurrentAttempt = false
        localErrorNotice = null
        refresh()
        issueInitialConnectAttempt(routeId, name)
    }

    private fun handleStaleGmsCastModule(routeId: String, name: String): Boolean {
        val health = PhoneCastGmsHealth.checkHealth(context.applicationContext)
        if (health !is PhoneCastGmsHealth.ProbeResult.Stale) return false
        val routing = PhoneCastRouting.currentOrNull()
        val stationId = routing?.currentStationIdForRestart()
            ?: com.impostorlabs.streamingradio.playback.LivePlaybackHub.snapshot().activeChannelId
        val wasPlaying = routing?.isLocalPlaying() == true ||
            routing?.controller?.isRemotePlaying() == true ||
            com.impostorlabs.streamingradio.playback.LivePlaybackHub.snapshot().playbackRequested
        val restarted = PhoneCastGmsHealth.tryRecoverStaleCastTap(
            context = context,
            routeId = routeId,
            routeName = name,
            stationId = stationId,
            wasPlaying = wasPlaying,
            beforeRestart = { routing?.stopLocalPlaybackForRestart() }
        )
        clearConnectAttempt()
        pendingPostConnectAdds.clear()
        if (restarted) {
            onRequestDismiss()
        } else {
            localErrorNotice = context.getString(R.string.cast_chooser_err_gms_updated)
            refresh()
        }
        return true
    }

    private fun issueInitialConnectAttempt(routeId: String, name: String) {
        connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        connectAwaitingRetry = false

        val selected = selectRouteHandlerForTest?.invoke(routeId) ?: selectVerifiedChooserRoute(routeId)
        if (!selected) {
            handleInitialConnectFailure("selectFailed")
            return
        }

        val timeout = Runnable {
            connectTimeoutRunnable = null
            handleInitialConnectFailure("timeout")
        }
        connectTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, CONNECT_ATTEMPT_TIMEOUT_MS)
        checkConnectReadiness()
    }

    private fun handleInitialConnectFailure(reason: String) {
        val routeId = connectingRouteId ?: return
        val name = connectingRouteName ?: return
        connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        readyPollRunnable?.let { mainHandler.removeCallbacks(it) }
        readyPollRunnable = null

        if (handleStaleGmsCastModule(routeId, name)) return

        val nextRetry = connectRetryAttempt + 1
        if (nextRetry <= MAX_CONNECT_RETRIES && isShowingProvider()) {
            connectRetryAttempt = nextRetry
            connectAwaitingRetry = true
            PhoneDiagnosticLog.record(
                "CastChooser",
                "connectRetry=$nextRetry/$MAX_CONNECT_RETRIES reason=$reason route=${PhoneDiagnosticLog.redactIdentity(routeId)}"
            )
            refresh()
            val retryTask = Runnable {
                connectRetryRunnable = null
                if (connectingRouteId != routeId || !isShowingProvider()) return@Runnable
                PhoneCastRouting.currentOrNull()?.refreshDiscovery()
                issueInitialConnectAttempt(routeId, name)
            }
            connectRetryRunnable = retryTask
            mainHandler.postDelayed(retryTask, if (nextRetry == 1) 800L else 1_200L)
            return
        }

        clearConnectAttempt()
        pendingPostConnectAdds.clear()
        localErrorNotice = context.getString(R.string.cast_chooser_err_connect_failed, name)
        refresh()
    }

    private fun selectVerifiedChooserRoute(routeId: String): Boolean = runCatching {
        val router = fallbackAxRouter ?: MediaRouter.getInstance(context)
        val selector = resolvedRouteSelector() ?: return false
        val targetKey = PhoneCastSpeakerState.canonicalKey(routeId)
        val match = router.routes.firstOrNull { route ->
            !route.isDefault && route.isEnabled &&
                route.matchesSelector(selector) &&
                (route.id == routeId || PhoneCastSpeakerState.canonicalKey(route.id) == targetKey)
        } ?: return false
        PhoneDiagnosticLog.record("CastChooser", "select=${PhoneDiagnosticLog.redactIdentity(match.id)}")
        match.select()
        true
    }.getOrDefault(false)

    internal fun checkConnectReadiness() {
        if (connectingRouteId == null || !isShowingProvider()) return
        val testReady = isSessionReadyForTest
        val ready = if (testReady != null) {
            testReady()
        } else {
            val session = runCatching {
                CastContext.getSharedInstance(context).sessionManager.currentCastSession
            }.getOrNull()
            if (session == null || !session.isConnected) {
                false
            } else {
                val now = SystemClock.elapsedRealtime()
                if (connectedSinceMs == 0L) connectedSinceMs = now
                val routing = PhoneCastRouting.currentOrNull()
                val remote = session.remoteMediaClient
                val mediaReady = routing == null ||
                    routing.controller.isCasting() ||
                    remote?.mediaStatus != null ||
                    (remote != null && routing.controller.isSessionStatusConfirmed(session, remote)) ||
                    (now - connectedSinceMs) >= POST_CONNECT_WAIT_MS
                if (!mediaReady && readyPollRunnable == null) {
                    val poll = Runnable {
                        readyPollRunnable = null
                        checkConnectReadiness()
                    }
                    readyPollRunnable = poll
                    mainHandler.postDelayed(poll, 150L)
                }
                mediaReady
            }
        }
        if (!ready) return

        clearConnectAttempt()
        rebindCurrentSession()
        if (!notifiedConnectedForCurrentAttempt) {
            notifiedConnectedForCurrentAttempt = true
            onSessionConnectedCallback?.invoke()
        }
        refresh()
    }

    private fun clearConnectAttempt() {
        connectingRouteId = null
        connectingRouteName = null
        connectRetryAttempt = 0
        connectAwaitingRetry = false
        connectedSinceMs = 0L
        connectTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        connectRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        connectRetryRunnable = null
        readyPollRunnable?.let { mainHandler.removeCallbacks(it) }
        readyPollRunnable = null
    }

    private fun requestSwitchOrIdleSelect(
        coordinator: PhoneCastSpeakerCoordinator?,
        routeId: String,
        name: String,
        aliases: Set<String>
    ) {
        if (handleStaleGmsCastModule(routeId, name)) return
        val routing = PhoneCastRouting.currentOrNull()
        val hasLoadedCastMedia = routing == null ||
            routing.controller.isCasting() ||
            routing.controller.pendingTargetStationId() != null
        if (hasLoadedCastMedia) {
            coordinator?.requestSwitchDestination(routeId, name, aliases)
        } else {
            PhoneCastVerboseLog.log("Dialog", "TAP idleSwitch name='$name' routeId=$routeId scrollY=${scrollView?.scrollY}")
            if (!routing.selectVerifiedAxRoute(routeId)) {
                localErrorNotice = context.getString(R.string.cast_chooser_err_connect_failed, name)
            }
        }
    }

    private fun triggerBulkAdd() {
        val routing = PhoneCastRouting.currentOrNull() ?: return
        val receiver = ownedReceiver() ?: return
        val snap = routing.readSpeakerSnapshot(explicitSession = receiver, explicitOwned = true)
        val targets = snap.state.addableSpeakers.map {
            PhoneCastSpeakerCoordinator.TargetItem(it.id, it.name, it.aliases)
        }
        if (targets.isNotEmpty()) {
            pinInteractionAnchor(speakersHeaderRow, speakersCard)
            localErrorNotice = null
            routing.speakerCoordinator.requestBulkAdd(targets)
            refresh()
        }
    }

    private fun evictMemberDragByKey(canonicalKey: String) {
        val matchingIds = (boundMemberDragIdentities.keys + activeMemberDrags.keys + memberTouchInProgress)
            .filter { PhoneCastSpeakerState.canonicalKey(it) == canonicalKey }
        matchingIds.forEach { id ->
            boundMemberDragIdentities.remove(id)
            activeMemberDrags.remove(id)
            memberTouchInProgress.remove(id)
            memberSettleUntilMs.remove(id)
            memberPendingVolumeRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        }
    }

    private fun verifyLiveMutationOwnership(
        expectedSession: CastSession?,
        expectedClient: RemoteMediaClient?
    ): CastSession? {
        val live = ownedReceiver() ?: return null
        if (expectedSession != null && live !== expectedSession) return null
        if (expectedClient != null && client !== expectedClient) return null
        return live
    }

    private fun invalidateGroupVolumeGesture() {
        volumeAttachmentEpoch += 1
        if (groupTouchInProgress) groupTouchInvalidated = true
        groupDragSession = null
        groupDragClient = null
        groupVolumeSettleUntilMs = 0L
        groupSettleSession = null
        groupSettleClient = null
        groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        groupVolumeSettleRunnable = null
    }

    private fun invalidateMemberVolumeGestures() {
        volumeAttachmentEpoch += 1
        activeMemberDrags.clear()
        boundMemberDragIdentities.clear()
        memberSettleUntilMs.clear()
        cancelPendingMemberVolumes()
    }

    private fun scheduleGroupVolumeSettle(boundSession: CastSession, boundClient: RemoteMediaClient) {
        groupSettleSession = boundSession
        groupSettleClient = boundClient
        groupVolumeSettleUntilMs = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        val reconcile = Runnable {
            groupVolumeSettleUntilMs = 0L
            groupSettleSession = null
            groupSettleClient = null
            refresh()
        }
        groupVolumeSettleRunnable = reconcile
        mainHandler.postDelayed(reconcile, VOLUME_SETTLE_MS)
    }

    private fun scheduleCoalescedMemberVolume(
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?,
        memberRouteId: String,
        writableAxRouteId: String,
        value: Int,
        immediate: Boolean
    ) {
        memberPendingVolumeRunnables.remove(memberRouteId)?.let { mainHandler.removeCallbacks(it) }
        val execute = Runnable {
            memberPendingVolumeRunnables.remove(memberRouteId)
            if (verifyLiveMutationOwnership(boundSession, boundClient) == null) {
                refresh()
                return@Runnable
            }
            val wrote = memberVolumeHandlerForTest?.invoke(
                boundControllerId, memberRouteId, writableAxRouteId, value
            ) ?: run {
                val routing = PhoneCastRouting.currentOrNull() ?: return@Runnable
                routing.setVerifiedMemberVolume(boundControllerId, memberRouteId, writableAxRouteId, value)
            }
            memberLastWriteMs[memberRouteId] = SystemClock.elapsedRealtime()
            if (!wrote) {
                memberSettleUntilMs.remove(memberRouteId)
                refresh()
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - (memberLastWriteMs[memberRouteId] ?: 0L)
        if (immediate || elapsed >= MEMBER_VOLUME_COALESCE_MS) {
            execute.run()
        } else {
            memberPendingVolumeRunnables[memberRouteId] = execute
            mainHandler.postDelayed(execute, MEMBER_VOLUME_COALESCE_MS - elapsed)
        }
    }

    private fun cancelPendingMemberVolumes() {
        memberPendingVolumeRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        memberPendingVolumeRunnables.clear()
        memberLastWriteMs.clear()
    }

    private fun writeVolumeForBound(
        expectedSession: CastSession?,
        expectedClient: RemoteMediaClient?,
        value: Int
    ) {
        val receiver = verifyLiveMutationOwnership(expectedSession, expectedClient)
        if (receiver == null) {
            invalidateGroupVolumeGesture()
            refresh()
            return
        }
        try {
            val clamped = value.coerceIn(0, 50)
            if (clamped > 0 && receiver.isMute) receiver.setMute(false)
            receiver.volume = clamped / 50.0
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume command failed", error)
            refresh()
        }
    }

    private fun writeVolume(value: Int) {
        val receiver = ownedReceiver()
        if (receiver == null) {
            refresh()
            return
        }
        try {
            val clamped = value.coerceIn(0, 50)
            if (clamped > 0 && receiver.isMute) receiver.setMute(false)
            receiver.volume = clamped / 50.0
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume command failed", error)
            refresh()
        }
    }

    private fun activeWritableSpeakerHolders(): List<Triple<String, UnifiedSpeakerRowHolder, ActiveMemberDrag>> {
        val result = mutableListOf<Triple<String, UnifiedSpeakerRowHolder, ActiveMemberDrag>>()
        for (holder in speakerRowHolders.values) {
            if (holder.root.visibility != View.VISIBLE || holder.volRow.visibility != View.VISIBLE) continue
            if (!holder.seekBar.isEnabled) continue
            val speakerId = holder.boundSeekSpeakerId ?: continue
            val drag = boundMemberDragIdentities[speakerId] ?: continue
            if (drag.volMax <= 0) continue
            result.add(Triple(speakerId, holder, drag))
        }
        return result
    }

    private fun visibleActiveSpeakerHolders(): List<Pair<String, UnifiedSpeakerRowHolder>> {
        val result = mutableListOf<Pair<String, UnifiedSpeakerRowHolder>>()
        for (holder in speakerRowHolders.values) {
            if (holder.root.visibility != View.VISIBLE || holder.volRow.visibility != View.VISIBLE) continue
            if (holder.indicator.state == AirPlayCheckCircle.State.UNSELECTED) continue
            val speakerId = holder.boundSeekSpeakerId ?: holder.canonicalKey
            if (holder.seekBar.max <= 0) continue
            result.add(speakerId to holder)
        }
        return result
    }

    private fun captureMasterDragMemberBaselines() {
        masterDragMemberBaselines.clear()
        for ((speakerId, holder) in visibleActiveSpeakerHolders()) {
            masterDragMemberBaselines[speakerId] = holder.seekBar.progress to holder.seekBar.max
        }
    }

    private fun scaledMemberDelta(deltaMaster: Int, volMax: Int): Int {
        if (deltaMaster == 0 || volMax <= 0) return 0
        val raw = (deltaMaster / 50f) * volMax
        val rounded = raw.roundToInt()
        return if (rounded != 0) rounded else if (deltaMaster > 0) 1 else -1
    }

    private fun applyRelativeMembersFromBaselines(deltaMaster: Int, immediate: Boolean): Boolean {
        val writable = activeWritableSpeakerHolders()
        if (writable.size <= 1) return false
        val settleUntil = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        for ((speakerId, holder, drag) in writable) {
            val baseline = masterDragMemberBaselines[speakerId]?.first ?: holder.seekBar.progress
            val nextVal = (baseline + scaledMemberDelta(deltaMaster, drag.volMax)).coerceIn(0, drag.volMax)
            holder.seekBar.progress = nextVal
            holder.pct.text = "${((nextVal.toFloat() / drag.volMax) * 100f).roundToInt()}%"
            cachedMemberVolumeByKey[holder.canonicalKey] = nextVal to drag.volMax
            memberSettleUntilMs[speakerId] = settleUntil
            scheduleCoalescedMemberVolume(
                boundSession = drag.session,
                boundClient = drag.client,
                boundControllerId = drag.controllerId,
                memberRouteId = speakerId,
                writableAxRouteId = drag.writableAxRouteId,
                value = nextVal,
                immediate = immediate
            )
        }
        return true
    }

    private fun adjustAllActiveSpeakersRelatively(deltaMaster: Int, immediate: Boolean): Boolean {
        val writable = activeWritableSpeakerHolders()
        if (writable.size <= 1) return false
        val settleUntil = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        for ((speakerId, holder, drag) in writable) {
            val nextVal = (holder.seekBar.progress + scaledMemberDelta(deltaMaster, drag.volMax))
                .coerceIn(0, drag.volMax)
            holder.seekBar.progress = nextVal
            holder.pct.text = "${((nextVal.toFloat() / drag.volMax) * 100f).roundToInt()}%"
            cachedMemberVolumeByKey[holder.canonicalKey] = nextVal to drag.volMax
            memberSettleUntilMs[speakerId] = settleUntil
            scheduleCoalescedMemberVolume(
                boundSession = drag.session,
                boundClient = drag.client,
                boundControllerId = drag.controllerId,
                memberRouteId = speakerId,
                writableAxRouteId = drag.writableAxRouteId,
                value = nextVal,
                immediate = immediate
            )
        }
        return true
    }

    private fun syncVisibleMemberSlidersFromBaselines(deltaMaster: Int) {
        val settleUntil = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        for ((speakerId, holder) in visibleActiveSpeakerHolders()) {
            val volMax = holder.seekBar.max
            if (volMax <= 0) continue
            val baseline = masterDragMemberBaselines[speakerId]?.first ?: holder.seekBar.progress
            val nextVal = (baseline + scaledMemberDelta(deltaMaster, volMax)).coerceIn(0, volMax)
            holder.seekBar.progress = nextVal
            holder.pct.text = "${((nextVal.toFloat() / volMax) * 100f).roundToInt()}%"
            cachedMemberVolumeByKey[holder.canonicalKey] = nextVal to volMax
            memberSettleUntilMs[speakerId] = settleUntil
        }
    }

    private fun syncVisibleMemberSlidersByDelta(deltaMaster: Int) {
        if (deltaMaster == 0) return
        val settleUntil = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        for ((speakerId, holder) in visibleActiveSpeakerHolders()) {
            val volMax = holder.seekBar.max
            if (volMax <= 0) continue
            val nextVal = (holder.seekBar.progress + scaledMemberDelta(deltaMaster, volMax))
                .coerceIn(0, volMax)
            holder.seekBar.progress = nextVal
            holder.pct.text = "${((nextVal.toFloat() / volMax) * 100f).roundToInt()}%"
            cachedMemberVolumeByKey[holder.canonicalKey] = nextVal to volMax
            memberSettleUntilMs[speakerId] = settleUntil
        }
    }

    fun handleVolumeKeyDown(keyCode: Int): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }
        if (!hasConnectedCastSession()) return false
        val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
        val view = slider
        if (adjustAllActiveSpeakersRelatively(direction, immediate = true)) {
            val writable = activeWritableSpeakerHolders()
            val avgNormalized = if (writable.isNotEmpty()) {
                writable.map { (_, holder, drag) ->
                    (holder.seekBar.progress.toFloat() / drag.volMax) * 50f
                }.average().roundToInt().coerceIn(0, 50)
            } else {
                ((view?.progress ?: 0) + direction).coerceIn(0, 50)
            }
            groupVolumeOptimisticValue = avgNormalized
            view?.progress = avgNormalized
            volumePct?.text = "${avgNormalized * 2}%"
            val live = ownedReceiver()
            val remote = client
            if (live != null && remote != null) {
                scheduleGroupVolumeSettle(live, remote)
            }
            return true
        }
        if (view?.isEnabled == true) {
            val value = (view.progress + direction).coerceIn(0, 50)
            groupVolumeOptimisticValue = value
            view.progress = value
            volumePct?.text = "${value * 2}%"
            writeVolume(value)
            syncVisibleMemberSlidersByDelta(direction)
            val live = ownedReceiver()
            val remote = client
            if (live != null && remote != null) {
                scheduleGroupVolumeSettle(live, remote)
            }
        }
        return true
    }

    fun handleVolumeKeyUp(keyCode: Int): Boolean =
        hasConnectedCastSession() && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)

    private fun iconForKind(kind: PhoneCastSpeakerState.SpeakerKind): Int = when (kind) {
        PhoneCastSpeakerState.SpeakerKind.DISPLAY -> R.drawable.phone_ic_tv_display
        PhoneCastSpeakerState.SpeakerKind.GROUP -> R.drawable.phone_ic_speaker_group
        PhoneCastSpeakerState.SpeakerKind.SPEAKER -> R.drawable.phone_ic_speaker
    }

    private fun clearInteractionAnchor() {
        interactionAnchorPrimary = null
        interactionAnchorFallback = null
        interactionAnchorExpiresMs = 0L
    }

    private fun pinInteractionAnchor(primary: View?, fallback: View?) {
        interactionAnchorPrimary = primary
        interactionAnchorFallback = fallback
        interactionAnchorExpiresMs = SystemClock.elapsedRealtime() + INTERACTION_ANCHOR_TTL_MS
    }

    private fun clearPendingScrollAnchor() {
        val listener = pendingScrollAnchorListener
        pendingScrollAnchorListener = null
        pendingScrollAnchor = null
        if (listener == null) return
        runCatching {
            scrollView?.viewTreeObserver?.let { vto ->
                if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            }
        }
    }

    private fun topRelativeToBody(view: View, body: View): Int {
        var top = 0
        var cur: View? = view
        while (cur != null && cur !== body) {
            top += cur.top
            cur = cur.parent as? View
        }
        return top
    }

    private fun captureScrollAnchor(
        targetSpeakerKeys: Set<String>,
        targetGroupKeys: Set<String>,
        targetDisplayKeys: Set<String>
    ): Pair<View, Int>? {
        val sv = scrollView ?: return null
        val body = bodyContentView ?: return null
        val survivingViews = linkedSetOf<View>()
        val candidates = mutableListOf<View>()
        groupsCard?.takeIf { it.visibility == View.VISIBLE }?.let { survivingViews.add(it) }
        groupRowHolders.forEach { (key, holder) ->
            if (key in targetGroupKeys && holder.root.visibility == View.VISIBLE) {
                survivingViews.add(holder.root)
                candidates.add(holder.root)
            }
        }
        speakersCard?.takeIf { it.visibility == View.VISIBLE }?.let { survivingViews.add(it) }
        speakerRowHolders.forEach { (key, holder) ->
            if (key in targetSpeakerKeys && holder.root.visibility == View.VISIBLE) {
                survivingViews.add(holder.root)
                candidates.add(holder.root)
            }
        }
        displaysCard?.takeIf { it.visibility == View.VISIBLE }?.let { survivingViews.add(it) }
        displayRowHolders.forEach { (key, holder) ->
            if (key in targetDisplayKeys && holder.root.visibility == View.VISIBLE) {
                survivingViews.add(holder.root)
                candidates.add(holder.root)
            }
        }
        val scrollY = sv.scrollY
        pendingScrollAnchor?.takeIf { it.first in survivingViews }?.let { return it }
        val now = SystemClock.elapsedRealtime()
        if (now <= interactionAnchorExpiresMs) {
            val pinned = interactionAnchorPrimary?.takeIf { it in survivingViews }
                ?: interactionAnchorFallback?.takeIf { it in survivingViews }
            if (pinned != null) {
                val viewportOffset = topRelativeToBody(pinned, body) - scrollY
                return pinned to viewportOffset
            }
        } else {
            clearInteractionAnchor()
        }
        if (scrollY <= 0) return null
        var bestVisible: Pair<View, Int>? = null
        var bestVisibleTop = Int.MAX_VALUE
        var bestIntersecting: Pair<View, Int>? = null
        var bestIntersectingTop = Int.MAX_VALUE
        for (view in candidates) {
            val top = topRelativeToBody(view, body)
            val bottom = top + view.height
            if (bottom <= scrollY) continue
            val viewportOffset = top - scrollY
            if (top < bestIntersectingTop) {
                bestIntersectingTop = top
                bestIntersecting = view to viewportOffset
            }
            if (top >= scrollY && top < bestVisibleTop) {
                bestVisibleTop = top
                bestVisible = view to viewportOffset
            }
        }
        return bestVisible ?: bestIntersecting
    }

    private fun restoreScrollAnchorOnPreDraw(anchorView: View, viewportOffset: Int) {
        val sv = scrollView ?: return
        val body = bodyContentView ?: return
        clearPendingScrollAnchor()
        pendingScrollAnchor = anchorView to viewportOffset
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (sv.viewTreeObserver.isAlive) {
                    sv.viewTreeObserver.removeOnPreDrawListener(this)
                }
                if (pendingScrollAnchorListener !== this) return true
                pendingScrollAnchorListener = null
                pendingScrollAnchor = null
                sv.clearFocusSuppression()
                if (anchorView.visibility == View.VISIBLE && anchorView.parent != null) {
                    val newTop = topRelativeToBody(anchorView, body)
                    val maxScroll = (body.height - sv.height).coerceAtLeast(0)
                    val targetY = (newTop - viewportOffset).coerceIn(0, maxScroll)
                    if (targetY != sv.scrollY) {
                        sv.scrollTo(0, targetY)
                    }
                }
                return true
            }
        }
        pendingScrollAnchorListener = listener
        sv.viewTreeObserver.addOnPreDrawListener(listener)
    }

    /** Crisp Apple AirPlay-style circular checkmark / hollow circle indicator. */
    private class AirPlayCheckCircle(
        context: Context,
        private val accentColor: Int
    ) : View(context) {
        enum class State { UNSELECTED, SELECTED, SELECTED_LOCKED }

        var state: State = State.UNSELECTED
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = CIRCLE_OUTLINE_COLOR
            strokeWidth = context.resources.displayMetrics.density * 1.6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accentColor
        }
        private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = AppearanceTheme.current(context).onAccent
            strokeWidth = context.resources.displayMetrics.density * 2.1f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val checkPath = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) / 2f - strokePaint.strokeWidth
            when (state) {
                State.UNSELECTED -> {
                    canvas.drawCircle(cx, cy, r, strokePaint)
                }
                State.SELECTED, State.SELECTED_LOCKED -> {
                    fillPaint.color = accentColor
                    fillPaint.alpha = if (state == State.SELECTED_LOCKED) 215 else 255
                    canvas.drawCircle(cx, cy, r + strokePaint.strokeWidth * 0.45f, fillPaint)
                    checkPath.reset()
                    checkPath.moveTo(cx - r * 0.42f, cy + r * 0.02f)
                    checkPath.lineTo(cx - r * 0.12f, cy + r * 0.34f)
                    checkPath.lineTo(cx + r * 0.45f, cy - r * 0.28f)
                    canvas.drawPath(checkPath, checkPaint)
                }
            }
        }
    }

    private data class UnifiedSpeakerRowHolder(
        val canonicalKey: String,
        val root: LinearLayout,
        val topRow: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val subtitle: TextView,
        val indicator: AirPlayCheckCircle,
        val spinner: ProgressBar,
        val volRow: LinearLayout,
        val seekBar: SeekBar,
        val pct: TextView,
        val divider: View,
        var boundSeekSpeakerId: String? = null
    )

    private data class UnifiedGroupRowHolder(
        val canonicalKey: String,
        val root: LinearLayout,
        val row: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val subtitle: TextView,
        val chevron: ImageView,
        val check: AirPlayCheckCircle,
        val spinner: ProgressBar,
        val divider: View
    )

    private class ModalPanelLayout(
        context: Context,
        private val headerView: View,
        private val headerDivider: View,
        private val scrollBody: ScrollView,
        private val bodyContent: LinearLayout,
        private val footerDivider: View,
        private val footerView: View,
        private val largeFont: Boolean,
        private val onSwipeDismiss: () -> Unit
    ) : LinearLayout(context) {
        private var footerSticky = true
        private var pendingModeSwitch = false
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var trackingSwipe = false
        private var draggingSheet = false
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragStartRawY = 0f
        private var lastRawY = 0f
        private var lastEventTimeMs = 0L
        private var lastVelocityPxPerSec = 0f

        private fun isPointInView(view: View, localX: Float, localY: Float): Boolean =
            localX >= view.left && localX <= view.right && localY >= view.top && localY <= view.bottom

        private fun isPointInSeekBar(parent: View, x: Float, y: Float): Boolean {
            if (parent is SeekBar) return true
            if (parent is ViewGroup) {
                for (i in parent.childCount - 1 downTo 0) {
                    val child = parent.getChildAt(i)
                    if (child.visibility != View.VISIBLE) continue
                    val cx = x + parent.scrollX - child.left
                    val cy = y + parent.scrollY - child.top
                    if (cx >= 0f && cx < child.width && cy >= 0f && cy < child.height) {
                        if (isPointInSeekBar(child, cx, cy)) return true
                    }
                }
            }
            return false
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    draggingSheet = false
                    lastVelocityPxPerSec = 0f
                    val inHeader = isPointInView(headerView, ev.x, ev.y)
                    val atTopOfScroll = scrollBody.scrollY <= 0 && !isPointInSeekBar(this, ev.x, ev.y)
                    trackingSwipe = inHeader || atTopOfScroll
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    lastRawY = ev.rawY
                    lastEventTimeMs = ev.eventTime
                }
                MotionEvent.ACTION_MOVE -> {
                    if (trackingSwipe) {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (dy > touchSlop && dy > abs(dx) * 1.25f) {
                            draggingSheet = true
                            dragStartRawY = ev.rawY
                            lastRawY = ev.rawY
                            lastEventTimeMs = ev.eventTime
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                        if (abs(dx) > touchSlop || dy < -touchSlop) {
                            trackingSwipe = false
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    trackingSwipe = false
                    draggingSheet = false
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!draggingSheet && !trackingSwipe) {
                return super.onTouchEvent(ev)
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dyFromDown = ev.rawY - downRawY
                    if (!draggingSheet && dyFromDown > touchSlop) {
                        draggingSheet = true
                        dragStartRawY = ev.rawY
                    }
                    if (draggingSheet) {
                        val dt = (ev.eventTime - lastEventTimeMs).coerceAtLeast(1L)
                        lastVelocityPxPerSec = ((ev.rawY - lastRawY) / dt.toFloat()) * 1000f
                        lastRawY = ev.rawY
                        lastEventTimeMs = ev.eventTime
                        translationY = (ev.rawY - dragStartRawY).coerceAtLeast(0f)
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val wasDragging = draggingSheet
                    trackingSwipe = false
                    draggingSheet = false
                    if (wasDragging) {
                        val dismissDistance = PhoneUi.dp(context, 72).toFloat()
                        val dismissVelocity = PhoneUi.dp(context, 500).toFloat()
                        if (translationY >= dismissDistance || lastVelocityPxPerSec >= dismissVelocity) {
                            if (height <= 0 || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
                                translationY = 0f
                                onSwipeDismiss()
                            } else {
                                animate()
                                    .translationY(height.toFloat())
                                    .setDuration(150L)
                                    .withEndAction {
                                        translationY = 0f
                                        onSwipeDismiss()
                                    }
                                    .start()
                            }
                        } else if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                            animate().translationY(0f).setDuration(180L).start()
                        } else {
                            translationY = 0f
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = draggingSheet
                    trackingSwipe = false
                    draggingSheet = false
                    if (wasDragging) {
                        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                            animate().translationY(0f).setDuration(180L).start()
                        } else {
                            translationY = 0f
                        }
                        return true
                    }
                }
            }
            return super.onTouchEvent(ev)
        }

        init {
            orientation = VERTICAL
            addView(headerView, LayoutParams(-1, -2))
            addView(headerDivider, LayoutParams(-1, PhoneUi.dp(context, 1)))
            addView(scrollBody, LayoutParams(-1, -2))
            val initialAvail = computeAvailableHeightPx()
            val constrainedInitially = initialAvail < PhoneUi.dp(context, 520) ||
                (largeFont && initialAvail < PhoneUi.dp(context, 680))
            if (constrainedInitially) {
                footerSticky = false
                bodyContent.addView(
                    footerDivider,
                    LayoutParams(-1, PhoneUi.dp(context, 1)).apply { topMargin = PhoneUi.dp(context, 12) }
                )
                bodyContent.addView(footerView, LayoutParams(-1, -2))
            } else {
                footerSticky = true
                addView(footerDivider, LayoutParams(-1, PhoneUi.dp(context, 1)))
                addView(footerView, LayoutParams(-1, -2))
            }
        }

        private fun computeAvailableHeightPx(): Int {
            val usablePx = if (Build.VERSION.SDK_INT >= 30) {
                runCatching {
                    val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    val metrics = wm?.currentWindowMetrics
                    if (metrics != null) {
                        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                        )
                        (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(0)
                    } else 0
                }.getOrDefault(0)
            } else {
                val frame = Rect()
                runCatching { getWindowVisibleDisplayFrame(frame) }
                if (frame.height() > 0) frame.height() else 0
            }
            val fallbackPx = context.resources.displayMetrics.heightPixels
            val basePx = if (usablePx > 0) minOf(usablePx, fallbackPx) else fallbackPx
            return ((basePx * 0.88f).roundToInt()).coerceAtLeast(PhoneUi.dp(context, 240))
        }

        private fun scheduleFallbackToScrollingFooter() {
            if (pendingModeSwitch || !footerSticky) return
            pendingModeSwitch = true
            post {
                pendingModeSwitch = false
                if (!footerSticky) return@post
                footerSticky = false
                removeView(footerDivider)
                removeView(footerView)
                bodyContent.addView(
                    footerDivider,
                    LayoutParams(-1, PhoneUi.dp(context, 1)).apply { topMargin = PhoneUi.dp(context, 12) }
                )
                bodyContent.addView(footerView, LayoutParams(-1, -2))
                requestLayout()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val verticalBudget = computeAvailableHeightPx()
            val specMode = MeasureSpec.getMode(heightMeasureSpec)
            val specSize = MeasureSpec.getSize(heightMeasureSpec)
            val maxHeight = if (specMode == MeasureSpec.UNSPECIFIED || specSize <= 0) {
                verticalBudget
            } else {
                minOf(specSize, verticalBudget)
            }
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val widthSize = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val childWidthSpec = if (widthMode != MeasureSpec.UNSPECIFIED && widthSize > 0) {
                MeasureSpec.makeMeasureSpec(widthSize, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(widthSize, widthMode)
            }
            val atMostMax = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
            headerView.measure(childWidthSpec, atMostMax)
            headerDivider.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(PhoneUi.dp(context, 1), MeasureSpec.EXACTLY))

            if (footerSticky) {
                val footVisible = footerView.visibility != View.GONE
                val footDivH = if (footVisible && footerDivider.visibility != View.GONE) {
                    footerDivider.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(PhoneUi.dp(context, 1), MeasureSpec.EXACTLY))
                    footerDivider.measuredHeight
                } else 0
                val footH = if (footVisible) {
                    footerView.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    footerView.measuredHeight
                } else 0

                val fixedHeight = headerView.measuredHeight +
                    headerDivider.measuredHeight +
                    footDivH + footH +
                    paddingTop + paddingBottom
                val remainingForBody = (maxHeight - fixedHeight).coerceAtLeast(0)
                if (footVisible && remainingForBody < PhoneUi.dp(context, 120)) {
                    scheduleFallbackToScrollingFooter()
                }
                scrollBody.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(remainingForBody, MeasureSpec.AT_MOST))
                val totalHeight = (fixedHeight + scrollBody.measuredHeight).coerceAtMost(maxHeight)
                val measuredW = maxOf(
                    headerView.measuredWidth,
                    scrollBody.measuredWidth,
                    if (footVisible) footerView.measuredWidth else 0
                ) + paddingLeft + paddingRight
                setMeasuredDimension(
                    resolveSize(measuredW, widthMeasureSpec),
                    resolveSize(totalHeight, heightMeasureSpec)
                )
            } else {
                val fixedHeight = headerView.measuredHeight +
                    headerDivider.measuredHeight +
                    paddingTop + paddingBottom
                val remainingForScroll = (maxHeight - fixedHeight).coerceAtLeast(0)
                scrollBody.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(remainingForScroll, MeasureSpec.AT_MOST))
                val totalHeight = (fixedHeight + scrollBody.measuredHeight).coerceAtMost(maxHeight)
                val measuredW = maxOf(headerView.measuredWidth, scrollBody.measuredWidth) +
                    paddingLeft + paddingRight
                setMeasuredDimension(
                    resolveSize(measuredW, widthMeasureSpec),
                    resolveSize(totalHeight, heightMeasureSpec)
                )
            }
        }
    }

    /** Apple-style rounded pill volume bar track clipped crisply to exact thickness. */
    private class PillTrackDrawable(
        trackColor: Int,
        fillColor: Int,
        private val trackHeightPx: Float
    ) : Drawable() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
        private val pillRect = RectF()
        private val clipPath = Path()
        private var currentAlpha = 255

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val h = minOf(trackHeightPx, b.height().toFloat().coerceAtLeast(1f))
            val cy = b.exactCenterY()
            val r = h / 2f
            pillRect.set(b.left.toFloat(), cy - r, b.right.toFloat(), cy + r)

            val save = canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(pillRect, r, r, Path.Direction.CW)
            canvas.clipPath(clipPath)
            canvas.drawRect(pillRect, bgPaint)
            val fraction = (level / 10_000f).coerceIn(0f, 1f)
            if (fraction > 0f) {
                val fillRight = pillRect.left + pillRect.width() * fraction
                canvas.drawRect(pillRect.left, pillRect.top, fillRight, pillRect.bottom, fillPaint)
            }
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            currentAlpha = alpha
            bgPaint.alpha = alpha
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        override fun getAlpha(): Int = currentAlpha

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bgPaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Android Drawable")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class AnchoredScrollView(context: Context) : ScrollView(context) {
        var onExplicitRevealRequest: (() -> Unit)? = null
        var onUserManualScroll: (() -> Unit)? = null
        private var suppressFocusScrollUntilPostLayout = false
        private var inExplicitRectRequest = false
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downY = 0f
        private var trackingTouch = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.y
                    trackingTouch = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (trackingTouch && abs(ev.y - downY) > touchSlop) {
                        trackingTouch = false
                        onUserManualScroll?.invoke()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> trackingTouch = false
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_MOVE &&
                trackingTouch && abs(ev.y - downY) > touchSlop
            ) {
                trackingTouch = false
                onUserManualScroll?.invoke()
            }
            return super.onTouchEvent(ev)
        }

        override fun performClick(): Boolean = super.performClick()

        fun beginReconcileFocusSuppression() {
            suppressFocusScrollUntilPostLayout = true
        }

        fun finishReconcilePass() {
            if (!isLayoutRequested) {
                suppressFocusScrollUntilPostLayout = false
            }
        }

        fun clearFocusSuppression() {
            suppressFocusScrollUntilPostLayout = false
        }

        override fun requestChildFocus(child: View?, focused: View?) {
            if (suppressFocusScrollUntilPostLayout && !inExplicitRectRequest) return
            super.requestChildFocus(child, focused)
        }

        override fun requestChildRectangleOnScreen(
            child: View,
            rectangle: Rect,
            immediate: Boolean
        ): Boolean {
            onExplicitRevealRequest?.invoke()
            inExplicitRectRequest = true
            return try {
                super.requestChildRectangleOnScreen(child, rectangle, immediate)
            } finally {
                inExplicitRectRequest = false
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            suppressFocusScrollUntilPostLayout = false
        }

        override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int =
            if (suppressFocusScrollUntilPostLayout && !inExplicitRectRequest) 0
            else super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }

    internal companion object {
        const val SHEET_SURFACE = 0xFF1C1F24.toInt()
        const val SHEET_BORDER = 0xFF2E343E.toInt()
        const val GROUP_CARD = 0xFF252A32.toInt()
        const val GROUP_CARD_BORDER = 0xFF2E3540.toInt()
        const val CLOSE_CIRCLE_BG = 0xFF2B303A.toInt()
        const val TRANSPORT_CIRCLE_BG = 0xFF333A46.toInt()
        const val SLIDER_TRACK_BG = 0xFF3A414E.toInt()
        const val GRABBER_COLOR = 0xFF4B5360.toInt()
        const val INSET_DIVIDER = 0xFF323945.toInt()
        const val SECTION_MUTED = 0xFF8E97A6.toInt()
        const val CIRCLE_OUTLINE_COLOR = 0xFF778390.toInt()
        const val CHEVRON_MUTED = 0xFF778090.toInt()
        const val SOFT_CORAL = 0xFFFF6B6B.toInt()
        const val RIPPLE_COLOR = 0x26FFFFFF

        const val VOLUME_SETTLE_MS = 700L
        const val MEMBER_VOLUME_COALESCE_MS = 80L
        const val INTERACTION_ANCHOR_TTL_MS = 15_000L
        const val CONNECT_ATTEMPT_TIMEOUT_MS = 10_000L
        const val POST_CONNECT_WAIT_MS = 1_800L
        const val MAX_CONNECT_RETRIES = 2

        private fun matchesRouteId(a: String, b: String): Boolean =
            a == b || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(a) &&
                PhoneCastSpeakerState.isVerifiedGmsCastRouteId(b) &&
                PhoneCastSpeakerState.canonicalKey(a) == PhoneCastSpeakerState.canonicalKey(b))

        internal fun stabilizeDisplaySnapshot(
            raw: PhoneCastSpeakerState.Snapshot,
            override: PhoneCastSpeakerCoordinator.PendingVisualOverride,
            cachedActive: Map<String, PhoneCastSpeakerState.ActiveSpeaker>,
            cachedAvailable: Map<String, PhoneCastSpeakerState.AvailableSpeaker>,
            previousActiveOrder: List<String> = emptyList()
        ): PhoneCastSpeakerState.Snapshot {
            if (override.holdInAvailableIds.isEmpty() && override.holdInActiveIds.isEmpty()) {
                return raw
            }
            val active = raw.activeSpeakers.toMutableList()
            val addable = raw.addableSpeakers.toMutableList()

            if (override.holdInAvailableIds.isNotEmpty()) {
                val heldFromActive = active.filter { sp ->
                    override.holdInAvailableIds.any { matchesRouteId(sp.id, it) }
                }
                val removableFromActive = if (active.size > heldFromActive.size) heldFromActive else emptyList()
                if (removableFromActive.isNotEmpty()) {
                    active.removeAll { sp -> removableFromActive.any { it.id == sp.id } }
                }
                var addableModified = false
                override.holdInAvailableIds.forEach { heldId ->
                    val stillShownActive = active.any { matchesRouteId(it.id, heldId) }
                    if (!stillShownActive && addable.none { matchesRouteId(it.id, heldId) }) {
                        val moved = removableFromActive.firstOrNull { matchesRouteId(it.id, heldId) }
                        val restored = cachedAvailable[heldId]
                            ?: cachedAvailable.values.firstOrNull { matchesRouteId(it.id, heldId) }
                            ?: moved?.let {
                                PhoneCastSpeakerState.AvailableSpeaker(
                                    id = it.id,
                                    name = it.name,
                                    kind = it.kind,
                                    canAddToGroup = true,
                                    subtitle = it.subtitle,
                                    aliases = it.aliases
                                )
                            }
                        if (restored != null) {
                            addable.add(restored)
                            addableModified = true
                        }
                    }
                }
                if (addableModified) {
                    addable.sortWith(
                        compareBy<PhoneCastSpeakerState.AvailableSpeaker>(
                            { it.name.lowercase(Locale.ROOT) },
                            { it.id }
                        )
                    )
                }
            }

            if (override.holdInActiveIds.isNotEmpty()) {
                fun previousIndexOf(routeId: String): Int {
                    val idx = previousActiveOrder.indexOfFirst { matchesRouteId(it, routeId) }
                    return if (idx >= 0) idx else Int.MAX_VALUE
                }
                val toRestore = override.holdInActiveIds
                    .filter { heldId -> active.none { matchesRouteId(it.id, heldId) } }
                    .mapNotNull { heldId ->
                        val restored = cachedActive[heldId]
                            ?: cachedActive.values.firstOrNull { matchesRouteId(it.id, heldId) }
                        restored?.let { previousIndexOf(it.id) to it }
                    }
                    .sortedBy { it.first }

                var restoredAnyActive = false
                for ((prevIdx, restored) in toRestore) {
                    if (prevIdx == Int.MAX_VALUE) {
                        active.add(restored)
                    } else {
                        val insertIdx = active.indexOfFirst { existing -> previousIndexOf(existing.id) > prevIdx }
                        if (insertIdx >= 0) active.add(insertIdx, restored)
                        else active.add(prevIdx.coerceAtMost(active.size), restored)
                    }
                    restoredAnyActive = true
                }
                override.holdInActiveIds.forEach { heldId ->
                    addable.removeAll { matchesRouteId(it.id, heldId) }
                }
                if (restoredAnyActive) {
                    for (i in active.indices) {
                        val sp = active[i]
                        if (!sp.canDeselect && sp.migrationTargetRouteId == null) {
                            val prev = cachedActive[sp.id]
                                ?: cachedActive.values.firstOrNull { matchesRouteId(it.id, sp.id) }
                            if (prev?.migrationTargetRouteId != null && prev.migrationTargetName != null) {
                                active[i] = sp.copy(
                                    migrationTargetRouteId = prev.migrationTargetRouteId,
                                    migrationTargetName = prev.migrationTargetName,
                                    migrationTargetAliases = prev.migrationTargetAliases,
                                    migrationSurvivorIds = prev.migrationSurvivorIds
                                )
                            }
                        }
                    }
                }
            }

            return raw.copy(activeSpeakers = active, addableSpeakers = addable)
        }
    }
}
