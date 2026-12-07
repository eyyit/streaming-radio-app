// SPDX-License-Identifier: Apache-2.0
package com.impostorlabs.streamingradio.automotive

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.impostorlabs.streamingradio.AutomotiveUxGuard
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryFilter
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryStation
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.StationSearchOutcome
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.PlaylistNames
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.data.StationText
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.transfer.PhoneTransferClient
import com.impostorlabs.streamingradio.transfer.PrivateTransferStore
import com.impostorlabs.streamingradio.transfer.TransferConfig
import com.impostorlabs.streamingradio.transfer.TransferKind
import com.impostorlabs.streamingradio.transfer.TransferPayload
import com.impostorlabs.streamingradio.transfer.TransferPoll
import com.impostorlabs.streamingradio.transfer.TransferSession
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.ceil

/** Owns parked management views and their work without replacing the playing session. */
class RadioManagement(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val play: ((RadioStation, String) -> Unit)?,
    private val changed: () -> Unit,
    private val host: ViewGroup? = null
) {
    private val catalog = StationCatalog.get(activity)
    private val prefs = AppPreferences(activity)
    private val displayUnits = ManagementDisplayUnits(activity)
    private val hostedScreens = mutableListOf<HostedScreen>()
    private val workByDialog = mutableMapOf<Dialog, MutableList<Job>>()
    private val coveredAccessibility = mutableMapOf<View, Int>()
    private val coveredFocusability = mutableMapOf<ViewGroup, Int>()

    private val usesNativeManagementScale: Boolean
        get() = play == null

    private val accentColor: Int
        get() = AppearanceTheme.current(activity).accent

    private val mutedColor = AutomotiveDesign.MUTED

    private data class HostedScreen(val dialog: Dialog, val root: View)

    private class PlaylistValidation {
        var acceptedUrl: String? = null
        var isWorking = false
    }

    private fun dp(value: Int): Int = displayUnits.pixels(value)

    private fun actionHeightDp(): Int =
        if (usesNativeManagementScale) {
            AutomotiveDesign.LARGE_MANAGEMENT_ACTION_HEIGHT_DP
        } else {
            52
        }

    private fun settingsRowHeightDp(fullArea: Boolean): Int =
        if (fullArea) {
            displayUnits.fontScaledHeight(AutomotiveDesign.LARGE_MANAGEMENT_ROW_HEIGHT_DP)
        } else {
            AutomotiveDesign.SETTINGS_ROW_HEIGHT_DP
        }

    private fun rounded(color: Int, radiusDp: Int = 18): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun ripple(color: Int, radiusDp: Int = 18, tint: Int = 0x30ffffff) =
        RippleDrawable(ColorStateList.valueOf(tint), rounded(color, radiusDp), null)

    private fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun text(
        value: String,
        size: Float = 18f,
        color: Int = AutomotiveDesign.TEXT
    ): TextView = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    private fun managementText(
        value: String,
        nativeSize: Float,
        compactSize: Float,
        color: Int = AutomotiveDesign.TEXT
    ): TextView = text(
        value,
        if (usesNativeManagementScale) nativeSize else compactSize,
        color
    )

    private fun exposeButtonRole(view: TextView) {
        ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        })
    }

    private fun button(
        value: String,
        accent: Boolean = value == "Done",
        action: () -> Unit
    ): TextView = TextView(activity).apply {
        text = value
        textSize = if (usesNativeManagementScale) {
            AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP
        } else {
            AutomotiveDesign.BUTTON_TEXT_SP
        }
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(
            if (accent) AppearanceTheme.current(activity).onAccent else AutomotiveDesign.TEXT
        )
        gravity = Gravity.CENTER
        minHeight = dp(actionHeightDp())
        val horizontalPadding = dp(if (usesNativeManagementScale) 24 else 18)
        setPadding(horizontalPadding, dp(6), horizontalPadding, dp(6))
        isFocusable = true
        background = ripple(if (accent) accentColor else AutomotiveDesign.CONTROL)
        setOnClickListener { action() }
        exposeButtonRole(this)
    }

    private fun refreshDoneAppearance(view: View) {
        if (view is TextView && view.text.toString() == "Done") {
            view.setTextColor(AppearanceTheme.current(activity).onAccent)
            view.background = ripple(accentColor)
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                refreshDoneAppearance(view.getChildAt(index))
            }
        }
    }

    fun handleBack(): Boolean {
        if (StationImageDialog.handleBack(activity)) return true
        if (ThemePicker.handleBack()) return true
        val currentScreen = hostedScreens.lastOrNull() ?: return false
        currentScreen.dialog.dismiss()
        return true
    }

    fun close() {
        StationImageDialog.close(activity)
        ThemePicker.close()
        while (hostedScreens.isNotEmpty()) {
            hostedScreens.last().dialog.dismiss()
        }
    }

    private fun launchFor(dialog: Dialog, work: suspend () -> Unit) {
        // Register before starting: Main.immediate work can finish or dismiss its screen inline.
        val job = scope.launch(start = CoroutineStart.LAZY) { work() }
        synchronized(workByDialog) {
            workByDialog.getOrPut(dialog) { mutableListOf() }.add(job)
        }
        job.invokeOnCompletion {
            synchronized(workByDialog) {
                workByDialog[dialog]?.let { jobs ->
                    jobs.remove(job)
                    if (jobs.isEmpty()) workByDialog.remove(dialog)
                }
            }
        }
        job.start()
    }

    private fun cancelWorkFor(dialog: Dialog) {
        val jobs = synchronized(workByDialog) {
            workByDialog.remove(dialog)?.toList().orEmpty()
        }
        // Completion handlers may run inline, so cancel outside the tracked collection.
        jobs.forEach { it.cancel() }
    }

    private fun coverPlayerAccessibility() {
        val managementHost = host ?: return
        val parent = managementHost.parent as? ViewGroup ?: return
        for (index in 0 until parent.childCount) {
            val sibling = parent.getChildAt(index)
            if (sibling === managementHost) continue
            coveredAccessibility.putIfAbsent(sibling, sibling.importantForAccessibility)
            sibling.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (sibling is ViewGroup) {
                coveredFocusability.putIfAbsent(sibling, sibling.descendantFocusability)
                sibling.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
    }

    private fun restorePlayerAccessibility() {
        coveredAccessibility.forEach { (view, importance) ->
            view.importantForAccessibility = importance
        }
        coveredAccessibility.clear()
        coveredFocusability.forEach { (group, focusability) ->
            group.descendantFocusability = focusability
        }
        coveredFocusability.clear()
    }

    private fun stationLogo(station: RadioStation, owner: Dialog): ImageView {
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(AutomotiveDesign.FIELD, 24)
            clipToOutline = true
            contentDescription = "${station.title} station logo"
            setImageResource(R.drawable.station_artwork_fallback)
        }
        launchFor(owner) {
            try {
                val preview = withContext(ArtworkWorkScheduler.dispatcher) {
                    val artworkUri = SessionMetadataComposer(activity, prefs)
                        .stationArtworkUri(station)
                    BitmapArtworkLoader.loadStationPreview(activity, artworkUri)
                }
                if (preview != null) image.setImageDrawable(preview)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed preview leaves the station fallback visible.
            }
        }
        return image
    }

    private fun showScreen(
        title: String,
        dismissLabel: String = "Done",
        onClose: () -> Unit = {},
        scroll: Boolean = true,
        settingsLayout: Boolean = usesNativeManagementScale,
        build: (LinearLayout, Dialog) -> Unit
    ): Dialog {
        lateinit var root: LinearLayout
        var dismissalHandled = false

        fun releaseScreen(dialog: Dialog) {
            if (dismissalHandled) return
            dismissalHandled = true
            cancelWorkFor(dialog)
            hostedScreens.removeAll { it.dialog === dialog }
            host?.removeView(root)
            hostedScreens.lastOrNull()?.root?.visibility = View.VISIBLE
            if (hostedScreens.isEmpty()) {
                host?.visibility = View.GONE
                restorePlayerAccessibility()
            }
            onClose()
        }

        val dialog = object : Dialog(activity) {
            override fun dismiss() {
                if (host == null) {
                    super.dismiss()
                } else {
                    releaseScreen(this)
                }
            }
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        root = column().apply {
            val horizontalPadding = if (settingsLayout) 0 else dp(24)
            val verticalPadding = if (settingsLayout) 0 else dp(16)
            setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
            setBackgroundColor(AutomotiveDesign.CANVAS)
            isClickable = true
            isFocusable = true
        }
        val panel = column().apply {
            setPadding(dp(24), dp(12), dp(24), dp(20))
            background = if (settingsLayout) {
                rounded(Color.TRANSPARENT, 0)
            } else {
                rounded(AutomotiveDesign.SURFACE, 28)
            }
        }
        root.addView(panel, LinearLayout.LayoutParams(-1, -1))

        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val heading = text(
            title,
            if (settingsLayout) AutomotiveDesign.LARGE_MANAGEMENT_LABEL_SP else 30f
        ).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val headingHeight = if (settingsLayout) {
            AutomotiveDesign.LARGE_MANAGEMENT_HEADER_HEIGHT_DP
        } else {
            60
        }
        header.addView(heading, LinearLayout.LayoutParams(0, dp(headingHeight), 1f))

        val dismissButton = button(dismissLabel) { dialog.dismiss() }.apply {
            if (settingsLayout) {
                textSize = AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP
                minHeight = dp(AutomotiveDesign.LARGE_MANAGEMENT_ACTION_HEIGHT_DP)
                setPadding(dp(24), dp(8), dp(24), dp(8))
            }
        }
        val dismissHeight = if (settingsLayout) {
            AutomotiveDesign.LARGE_MANAGEMENT_ACTION_HEIGHT_DP
        } else {
            52
        }
        header.addView(dismissButton, LinearLayout.LayoutParams(-2, dp(dismissHeight)))
        panel.addView(header)

        val body = column()
        val content = if (scroll) {
            ScrollView(activity).apply {
                isFillViewport = settingsLayout
                clipToPadding = false
                addView(body)
            }
        } else {
            body
        }
        panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        if (host != null) {
            if (hostedScreens.isEmpty()) coverPlayerAccessibility()
            hostedScreens.lastOrNull()?.root?.visibility = View.GONE
            hostedScreens += HostedScreen(dialog, root)
            host.visibility = View.VISIBLE
            host.addView(root, ViewGroup.LayoutParams(-1, -1))
            build(body, dialog)
            return dialog
        }

        build(body, dialog)
        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener { releaseScreen(dialog) }
        dialog.show()
        dialog.window?.setLayout(
            displayUnits.windowWidth(0.94f),
            displayUnits.windowHeight(0.88f)
        )
        return dialog
    }

    private fun addAction(
        parent: LinearLayout,
        caption: String,
        bottomMarginDp: Int = 0,
        captionSize: Float = if (usesNativeManagementScale) {
            AutomotiveDesign.LARGE_MANAGEMENT_LABEL_SP
        } else {
            AutomotiveDesign.BUTTON_TEXT_SP
        },
        captionTypeface: Typeface? = null,
        action: () -> Unit
    ) {
        val nativeDone = usesNativeManagementScale && caption == "Done"
        val control = button(caption, action = action).apply {
            textSize = if (nativeDone) AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP else captionSize
            when {
                captionTypeface != null -> typeface = captionTypeface
                usesNativeManagementScale && !nativeDone -> {
                    typeface = Typeface.create(AutomotiveDesign.SETTINGS_FONT_FAMILY, Typeface.NORMAL)
                }
            }
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        val height = if (nativeDone) actionHeightDp() else settingsRowHeightDp(usesNativeManagementScale)
        parent.addView(control, LinearLayout.LayoutParams(-1, dp(height)).apply {
            topMargin = dp(8)
            bottomMargin = dp(bottomMarginDp)
        })
    }

    fun settings(onClose: () -> Unit = {}) {
        showSettings(
            includeArtworkTransitions = play != null,
            fullArea = play == null,
            onClose = onClose
        )
    }

    /** The native settings entry omits options belonging to the custom player. */
    fun nativeSettings(onClose: () -> Unit = {}) {
        showSettings(includeArtworkTransitions = false, fullArea = true, onClose = onClose)
    }

    private fun showSettings(
        includeArtworkTransitions: Boolean,
        fullArea: Boolean,
        onClose: () -> Unit
    ) {
        showScreen("Settings", onClose = onClose, settingsLayout = fullArea) { body, settingsDialog ->
            if (fullArea) body.setPadding(0, dp(12), 0, 0)

            fun settingsAction(parent: LinearLayout, caption: String, action: () -> Unit) {
                if (!fullArea) {
                    addAction(
                        parent,
                        caption,
                        captionSize = AutomotiveDesign.SETTINGS_LABEL_SP,
                        captionTypeface = Typeface.create(
                            AutomotiveDesign.SETTINGS_FONT_FAMILY,
                            Typeface.NORMAL
                        ),
                        action = action
                    )
                    return
                }
                val row = TextView(activity).apply {
                    text = caption
                    textSize = AutomotiveDesign.LARGE_MANAGEMENT_LABEL_SP
                    setTextColor(AutomotiveDesign.TEXT)
                    typeface = Typeface.create(AutomotiveDesign.SETTINGS_FONT_FAMILY, Typeface.NORMAL)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    maxLines = 2
                    isFocusable = true
                    contentDescription = caption
                    background = ripple(Color.TRANSPARENT, 12, 0x22ffffff)
                    setOnClickListener { action() }
                    exposeButtonRole(this)
                }
                addSettingsRow(parent, row, settingsRowHeightDp(fullArea))
            }

            fun settingsGroup(build: (LinearLayout) -> Unit) {
                val group = column().apply {
                    background = rounded(AutomotiveDesign.SURFACE, 20)
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                }
                body.addView(group, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(20)
                })
                build(group)
            }

            fun toggle(
                parent: LinearLayout,
                caption: String,
                selected: Boolean,
                update: (Boolean) -> Unit
            ) {
                val row = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    if (!fullArea) {
                        background = rounded(AutomotiveDesign.CONTROL)
                        setPadding(dp(12), 0, dp(16), 0)
                    }
                }
                val label = text(
                    caption,
                    if (fullArea) 36f else AutomotiveDesign.SETTINGS_LABEL_SP
                ).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    typeface = Typeface.create(AutomotiveDesign.SETTINGS_FONT_FAMILY, Typeface.NORMAL)
                    maxLines = if (fullArea) 2 else 1
                    if (fullArea) setPadding(dp(12), dp(4), dp(12), dp(4))
                }
                row.addView(
                    label,
                    LinearLayout.LayoutParams(0, dp(settingsRowHeightDp(fullArea)), 1f)
                )

                val control = Switch(activity).apply {
                    contentDescription = caption
                    if (fullArea) {
                        configureNativeSwitch(this)
                    } else {
                        thumbTintList = ColorStateList.valueOf(accentColor)
                        minHeight = dp(AutomotiveDesign.SETTINGS_SWITCH_HEIGHT_DP)
                    }
                    isChecked = selected
                    jumpDrawablesToCurrentState()
                    setOnCheckedChangeListener { _, enabled ->
                        update(enabled)
                        changed()
                    }
                }
                row.addView(
                    control,
                    LinearLayout.LayoutParams(
                        if (fullArea) dp(108) else -2,
                        dp(if (fullArea) 72 else AutomotiveDesign.SETTINGS_SWITCH_HEIGHT_DP)
                    ).apply {
                        if (fullArea) {
                            marginStart = dp(8)
                            marginEnd = dp(8)
                        }
                    }
                )

                if (fullArea) {
                    addSettingsRow(parent, row, settingsRowHeightDp(fullArea))
                } else {
                    parent.addView(
                        row,
                        LinearLayout.LayoutParams(
                            -1,
                            dp(settingsRowHeightDp(usesNativeManagementScale))
                        ).apply { topMargin = dp(8) }
                    )
                }
            }

            val chooseTheme: () -> Unit = {
                val settingsRoot = hostedScreens.firstOrNull {
                    it.dialog === settingsDialog
                }?.root
                settingsRoot?.visibility = View.GONE
                ThemePicker.show(
                    activity,
                    changed,
                    {
                        settingsRoot?.let {
                            refreshDoneAppearance(it)
                            it.visibility = View.VISIBLE
                        }
                    },
                    host = host
                )
            }

            var playModeCaption: TextView? = null
            fun refreshPlayModeCaption() {
                val caption = "Play mode · ${prefs.playMode.label}"
                playModeCaption?.text = caption
                playModeCaption?.contentDescription = caption
            }

            fun choosePlayMode() {
                showScreen("Play mode") { modeBody, modeDialog ->
                    val explanation = if (prefs.mostListenedModeEnabled) {
                        "Most listened applies to All stations and Favorites."
                    } else {
                        "Enable Most listened mode in Settings to unlock listening-time ranking."
                    }
                    modeBody.addView(text(explanation, if (fullArea) 24f else 17f, mutedColor))
                    QueuePlayMode.available(prefs.mostListenedModeEnabled).forEach { mode ->
                        modeBody.addView(
                            button(mode.label, accent = prefs.playMode == mode) {
                                prefs.playMode = mode
                                refreshPlayModeCaption()
                                changed()
                                modeDialog.dismiss()
                            },
                            LinearLayout.LayoutParams(-1, dp(actionHeightDp())).apply {
                                topMargin = dp(12)
                            }
                        )
                    }
                }
            }

            fun legalActions(parent: LinearLayout) {
                settingsAction(parent, "Privacy policy") {
                    showLegalDocument("Privacy policy", listOf("legal/privacy-policy.txt"))
                }
                settingsAction(parent, "Open-source licenses") {
                    showLegalDocument(
                        "Open-source licenses",
                        listOf(
                            "legal/open-source-notices.txt",
                            "legal/dependency-notices.txt",
                            "legal/runtime-dependency-notices.txt",
                            "legal/apache-2.0.txt",
                            "legal/lucide-isc.txt",
                            "legal/openai-loading-indicator-MIT.txt"
                        )
                    )
                }
            }

            if (fullArea) {
                settingsGroup { group ->
                    settingsAction(group, "Theme", chooseTheme)
                    settingsAction(group, "Manage playlists") { playlists() }
                    settingsAction(group, "Play mode · ${prefs.playMode.label}") { choosePlayMode() }
                    playModeCaption = group.getChildAt(group.childCount - 1) as? TextView
                    toggle(group, "Enable Most listened mode",prefs.mostListenedModeEnabled) {
                        prefs.mostListenedModeEnabled = it
                        refreshPlayModeCaption()
                    }
                    group.addView(
                        text(
                            "Adds Most listened to Play mode. Applies to All stations and Favorites.",
                            22f,
                            mutedColor
                        ).apply { setPadding(dp(12), 0, dp(12), dp(12)) }
                    )
                    toggle(group, "Automatic track and station artwork", prefs.onlineArtworkEnabled) {
                        prefs.onlineArtworkEnabled = it
                    }
                    settingsAction(group, "Refresh playlists") { refreshPlaylists() }
                }
                settingsGroup { legalActions(it) }
            } else {
                settingsAction(body, "Theme", chooseTheme)
                settingsAction(body, "Manage playlists") { playlists() }
                settingsAction(body, "Play mode · ${prefs.playMode.label}") { choosePlayMode() }
                playModeCaption = body.getChildAt(body.childCount - 1) as? TextView
                toggle(body, "Enable Most listened mode",prefs.mostListenedModeEnabled) {
                    prefs.mostListenedModeEnabled = it
                    refreshPlayModeCaption()
                }
                body.addView(
                    text(
                        "Adds Most listened to Play mode. Applies to All stations and Favorites.",
                        16f,
                        mutedColor
                    )
                )
                toggle(body, "Automatic track and station artwork", prefs.onlineArtworkEnabled) {
                    prefs.onlineArtworkEnabled = it
                }
                if (includeArtworkTransitions) {
                    toggle(body, "Animate artwork changes", prefs.artworkTransitionsEnabled) {
                        prefs.artworkTransitionsEnabled = it
                    }
                }
                settingsAction(body, "Refresh playlists") { refreshPlaylists() }
                legalActions(body)
            }
        }
    }

    private fun configureNativeSwitch(control: Switch) {
        fun track(enabled: Boolean) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(27).toFloat()
            setColor(if (enabled) accentColor else AutomotiveDesign.CONTROL)
            if (!enabled) setStroke(dp(2), AutomotiveDesign.BORDER)
            setSize(dp(108), dp(54))
        }

        control.apply {
            // Explicit shapes keep platform theme insets from changing the approved geometry.
            thumbDrawable = InsetDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                    setSize(dp(44), dp(44))
                },
                dp(5)
            )
            trackDrawable = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), track(true))
                addState(intArrayOf(), track(false))
            }
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = null
            background = null
            switchMinWidth = dp(108)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(72)
            showText = false
            splitTrack = false
        }
    }

    private fun addSettingsRow(parent: LinearLayout, row: View, heightDp: Int) {
        if (parent.childCount > 0) {
            val divider = View(activity).apply { setBackgroundColor(0x66778390) }
            parent.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            })
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, dp(heightDp)))
    }

    private fun showLegalDocument(title: String, assetPaths: List<String>) {
        showScreen(title) { body, _ ->
            val contents = assetPaths.joinToString("\n\n") { assetPath ->
                activity.assets.open(assetPath).bufferedReader().use { it.readText() }
            }
            body.addView(text(contents, 16f, mutedColor).apply { setTextIsSelectable(true) })
        }
    }

    fun playlists() {
        var overviewDialog: Dialog? = null

        fun renderOverview() {
            overviewDialog?.dismiss()
            overviewDialog = showScreen("Manage playlists") { body, _ ->
                val topActions = LinearLayout(activity)
                topActions.addView(
                    button("Browse directory", true) {
                        browseDirectory {
                            renderOverview()
                            changed()
                        }
                    },
                    LinearLayout.LayoutParams(0, dp(actionHeightDp()), 1f).apply {
                        marginEnd = dp(6)
                    }
                )
                topActions.addView(
                    button("+ Add playlist", false) {
                        editPlaylist(null) {
                            renderOverview()
                            changed()
                        }
                    },
                    LinearLayout.LayoutParams(0, dp(actionHeightDp()), 1f).apply {
                        marginStart = dp(6)
                    }
                )
                body.addView(
                    topActions,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(8)
                        bottomMargin = dp(12)
                    }
                )
                addAction(body, "Hidden and removed stations") { restoreStations() }
                addAction(body, "Refresh playlists", bottomMarginDp = 12) {
                    refreshPlaylists {
                        renderOverview()
                        changed()
                    }
                }

                val savedSources = catalog.playlists()
                if (savedSources.isEmpty()) {
                    body.addView(
                        text(
                            "No playlists yet. Browse the public directory or add an M3U URL to load stations.",
                            18f,
                            mutedColor
                        )
                    )
                }
                savedSources.forEach { source ->
                    val details = column()
                    val sourceTitle = if (source.isLocal) source.name else source.url.trim()
                    details.addView(
                        managementText(
                            sourceTitle,
                            AutomotiveDesign.LARGE_MANAGEMENT_LABEL_SP,
                            23f
                        ).apply {
                            setTypeface(null, Typeface.BOLD)
                            setSingleLine()
                            ellipsize = TextUtils.TruncateAt.MIDDLE
                            ViewCompat.setAccessibilityHeading(this, true)
                        },
                        LinearLayout.LayoutParams(-1, -2)
                    )
                    val storageCaption = when {
                        source.isDirectory -> " · Added from radio-browser.info"
                        source.isLocal -> " · Saved on device"
                        else -> ""
                    }
                    details.addView(
                        text(
                            "${catalog.sourceStations(source.id).size} stations$storageCaption",
                            16f,
                            mutedColor
                        )
                    )
                    body.addView(details, LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(12)
                        bottomMargin = dp(8)
                    })

                    val actions = LinearLayout(activity)
                    actions.addView(
                        button("Open") {
                            openSource(source.id) {
                                renderOverview()
                                changed()
                            }
                        },
                        LinearLayout.LayoutParams(0, dp(actionHeightDp()), 1f).apply {
                            marginEnd = dp(6)
                        }
                    )
                    actions.addView(
                        button("Remove") {
                            confirmPlaylistRemoval(source.id, source.name) {
                                renderOverview()
                                changed()
                            }
                        },
                        LinearLayout.LayoutParams(0, dp(actionHeightDp()), 1f).apply {
                            marginStart = dp(6)
                        }
                    )
                    body.addView(actions, LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = dp(20)
                    })
                }
                body.addView(
                    text(
                        "All stations combines these sources. Shared stream URLs appear once. " +
                            "Your saved order is kept when sources refresh.",
                        16f,
                        mutedColor
                    )
                )
            }
        }

        renderOverview()
    }

    fun browseDirectory(onChanged: () -> Unit) {
        val quickFilters = listOf(
            DirectoryFilter.POPULAR,
            DirectoryFilter.JAZZ,
            DirectoryFilter.INDIE,
            DirectoryFilter.NEWS,
            DirectoryFilter.CLASSICAL,
            DirectoryFilter.ROCK
        )
        var activeFilter = DirectoryFilter.POPULAR
        var searchExpanded = false
        var activeQuery = ""
        var activeSearchJob: Job? = null

        showScreen("Browse directory") { body, dialog ->
            val chipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val chipScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipRow)
            }
            body.addView(
                chipScroll,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(12)
                }
            )

            val searchRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
            }
            val searchField = EditText(activity).apply {
                hint = "Search stations, genre, or country"
                setTextColor(AutomotiveDesign.TEXT)
                setHintTextColor(mutedColor)
                textSize = if (usesNativeManagementScale) {
                    AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP
                } else {
                    18f
                }
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                minHeight = dp(actionHeightDp())
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = GradientDrawable().apply {
                    setColor(AutomotiveDesign.FIELD)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), AutomotiveDesign.BORDER)
                }
            }
            searchRow.addView(
                searchField,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = dp(8)
                }
            )
            lateinit var triggerSearch: () -> Unit
            searchRow.addView(
                button("Go", accent = true) {
                    activeQuery = searchField.text?.toString().orEmpty().trim()
                    triggerSearch()
                },
                LinearLayout.LayoutParams(-2, dp(actionHeightDp()))
            )
            searchField.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    activeQuery = searchField.text?.toString().orEmpty().trim()
                    triggerSearch()
                    true
                } else {
                    false
                }
            }
            body.addView(
                searchRow,
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(12)
                }
            )

            val resultsContainer = column()
            body.addView(resultsContainer, LinearLayout.LayoutParams(-1, -2))

            body.addView(
                text(
                    "Available while parked · Public directory via radio-browser.info (CC0)",
                    if (usesNativeManagementScale) 20f else 15f,
                    mutedColor
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(16)
                }
            )

            fun monogram(name: String): String {
                val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.isEmpty()) return "SR"
                if (words.size == 1) return words[0].take(2).uppercase(Locale.US)
                return "${words[0].first()}${words[1].first()}".uppercase(Locale.US)
            }

            val badgePalette = intArrayOf(
                0xFF3E667A.toInt(),
                0xFF9E683B.toInt(),
                0xFF4F6F6E.toInt(),
                0xFF3E694C.toInt(),
                0xFF6B5374.toInt(),
                0xFF7A4B56.toInt()
            )

            fun renderResults(stations: List<DirectoryStation>) {
                resultsContainer.removeAllViews()
                if (stations.isEmpty()) {
                    resultsContainer.addView(
                        text("No matching stations found. Try another filter.", 20f, mutedColor)
                    )
                    return
                }
                val tileSizeDp = if (usesNativeManagementScale) 112 else 64
                val rowMinHeightDp = if (usesNativeManagementScale) 128 else 84
                stations.forEach { station ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(rowMinHeightDp)
                        background = rounded(AutomotiveDesign.SURFACE, 18)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    val colorIndex = (station.name.hashCode() and 0x7fffffff) % badgePalette.size
                    val badge = TextView(activity).apply {
                        text = monogram(station.name)
                        textSize = if (usesNativeManagementScale) 32f else 20f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(AutomotiveDesign.TEXT)
                        gravity = Gravity.CENTER
                        background = rounded(badgePalette[colorIndex], 16)
                    }
                    row.addView(badge, LinearLayout.LayoutParams(dp(tileSizeDp), dp(tileSizeDp)))

                    val labels = column().apply {
                        setPadding(dp(16), 0, dp(12), 0)
                    }
                    labels.addView(
                        managementText(station.name, 28f, 20f).apply {
                            setTypeface(null, Typeface.BOLD)
                            setSingleLine()
                            ellipsize = TextUtils.TruncateAt.END
                        }
                    )
                    labels.addView(
                        managementText(
                            station.subtitle.ifBlank { "Internet radio" },
                            20f,
                            15f,
                            mutedColor
                        ).apply {
                            setSingleLine()
                            ellipsize = TextUtils.TruncateAt.END
                        }
                    )
                    row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))

                    val isAdded = catalog.hasStream(station.streamUrl)
                    val actionBtn = button(
                        if (isAdded) "Added ✓" else "+ Add",
                        accent = false
                    ) {
                        launchFor(dialog) {
                            if (catalog.hasStream(station.streamUrl)) {
                                catalog.removeDirectoryStation(station.streamUrl)
                            } else {
                                catalog.addDirectoryStationAsync(station)
                            }
                            onChanged()
                            renderResults(stations)
                        }
                    }.apply {
                        if (isAdded) {
                            setTextColor(accentColor)
                            background = GradientDrawable().apply {
                                setColor(AutomotiveDesign.FIELD)
                                cornerRadius = dp(18).toFloat()
                                setStroke(dp(2), accentColor)
                            }
                        }
                    }
                    row.addView(actionBtn, LinearLayout.LayoutParams(-2, dp(actionHeightDp())))

                    resultsContainer.addView(
                        row,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = dp(12)
                        }
                    )
                }
            }

            fun renderChips() {
                chipRow.removeAllViews()
                quickFilters.forEachIndexed { index, filter ->
                    val selected = filter == activeFilter
                    val chip = button(filter.label, accent = selected) {
                        if (activeFilter != filter) {
                            activeFilter = filter
                            renderChips()
                            triggerSearch()
                        }
                    }
                    chipRow.addView(
                        chip,
                        LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply {
                            if (index > 0) marginStart = dp(10)
                        }
                    )
                }
                val searchToggle = button("Search", accent = searchExpanded) {
                    searchExpanded = !searchExpanded
                    searchRow.visibility = if (searchExpanded) View.VISIBLE else View.GONE
                    renderChips()
                    if (searchExpanded) {
                        searchField.requestFocus()
                    }
                }
                chipRow.addView(
                    searchToggle,
                    LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply {
                        marginStart = dp(10)
                    }
                )
            }

            triggerSearch = {
                activeSearchJob?.cancel()
                resultsContainer.removeAllViews()
                resultsContainer.addView(
                    text("Loading stations…", if (usesNativeManagementScale) 24f else 18f, mutedColor)
                )
                val querySnapshot = activeQuery
                val filterSnapshot = activeFilter
                val job = scope.launch {
                    val outcome = try {
                        DirectoryLookupClient.searchStations(
                            query = querySnapshot,
                            filter = filterSnapshot,
                            limit = 30
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    }
                    when (outcome) {
                        is StationSearchOutcome.Success -> renderResults(outcome.stations)
                        StationSearchOutcome.Failure -> {
                            resultsContainer.removeAllViews()
                            resultsContainer.addView(
                                text("Could not reach the radio directory right now.", 20f, mutedColor)
                            )
                            resultsContainer.addView(
                                button("Retry", accent = false) { triggerSearch() },
                                LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply {
                                    topMargin = dp(12)
                                }
                            )
                        }
                    }
                }
                activeSearchJob = job
                synchronized(workByDialog) {
                    workByDialog.getOrPut(dialog) { mutableListOf() }.add(job)
                }
                job.invokeOnCompletion {
                    synchronized(workByDialog) {
                        workByDialog[dialog]?.let { jobs ->
                            jobs.remove(job)
                            if (jobs.isEmpty()) workByDialog.remove(dialog)
                        }
                    }
                }
            }

            renderChips()
            triggerSearch()
        }
    }

    private fun openSource(id: String, onChanged: () -> Unit) {
        val source = catalog.playlists().firstOrNull { it.id == id } ?: return
        lateinit var sourceDialog: Dialog

        sourceDialog = showScreen(source.name, scroll = false) { body, owner ->
            val actions = LinearLayout(activity)
            actions.addView(
                button("Edit") {
                    editPlaylist(id) {
                        sourceDialog.dismiss()
                        onChanged()
                        openSource(id, onChanged)
                    }
                },
                LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply {
                    marginEnd = dp(12)
                }
            )
            actions.addView(button("Remove") {
                confirmPlaylistRemoval(id, source.name) {
                    sourceDialog.dismiss()
                    onChanged()
                }
            })
            body.addView(actions)

            val sourceDescription = if (source.isLocal) {
                "${source.stationCount} stations · Saved on device; no remote refresh"
            } else {
                "${source.stationCount} stations · M3U source order"
            }
            body.addView(text(sourceDescription, 16f, mutedColor))

            val stationAdapter = SourceStationAdapter(id, owner)
            val stationList = ListView(activity).apply { dividerHeight = 0 }
            body.addView(stationList, LinearLayout.LayoutParams(-1, 0, 1f))
            stationList.divider = ColorDrawable(Color.TRANSPARENT)
            stationList.dividerHeight = dp(8)
            stationList.cacheColorHint = Color.TRANSPARENT
            stationList.adapter = stationAdapter
        }
    }

    private inner class SourceStationAdapter(
        private val sourceId: String,
        private val owner: Dialog
    ) : BaseAdapter() {
        private var stations = catalog.sourceStations(sourceId)

        override fun getCount(): Int = stations.size
        override fun getItem(position: Int): RadioStation = stations[position]
        override fun getItemId(position: Int): Long = stations[position].channelId.hashCode().toLong()

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View =
            stationRow(stations[position], sourceId, owner) {
                stations = catalog.sourceStations(sourceId)
                notifyDataSetChanged()
                changed()
            }
    }

    private fun stationRow(
        station: RadioStation,
        sourceId: String,
        owner: Dialog,
        onVisibilityChanged: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(AutomotiveDesign.CONTROL)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        row.addView(stationLogo(station, owner), LinearLayout.LayoutParams(dp(112), dp(112)).apply {
            marginEnd = dp(12)
        })

        val details = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(details, LinearLayout.LayoutParams(0, dp(112), 1f))
        val captions = column()
        details.addView(captions, LinearLayout.LayoutParams(0, -1, 1f))

        val stationName = text(station.title, 23f).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
        }
        if (play != null) {
            stationName.setOnClickListener { play.invoke(station, "/playlist/$sourceId") }
            exposeButtonRole(stationName)
        }
        captions.addView(stationName, LinearLayout.LayoutParams(-1, dp(32)))
        captions.addView(
            text(StationText.subtitle(station), 16f, mutedColor).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, dp(8), 0)
            },
            LinearLayout.LayoutParams(-1, dp(28))
        )

        val iconActions = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        details.addView(iconActions, LinearLayout.LayoutParams(dp(176), dp(80)))

        val favorite = ImageButton(activity).apply {
            fun renderFavorite() {
                val starred = station.channelId in prefs.starredIds
                isSelected = starred
                contentDescription = if (starred) {
                    "Remove ${station.title} from Favorites"
                } else {
                    "Add ${station.title} to Favorites"
                }
                setImageResource(
                    if (starred) {
                        R.drawable.ic_star_filled
                    } else {
                        R.drawable.ic_star_outline
                    }
                )
                setColorFilter(
                    if (starred) accentColor else Color.WHITE
                )
            }
            renderFavorite()
            background = rounded(Color.TRANSPARENT)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                prefs.toggleStar(station.channelId)
                catalog.starred()
                renderFavorite()
                changed()
            }
        }
        iconActions.addView(favorite, LinearLayout.LayoutParams(dp(80), dp(80)))
        iconActions.addView(
            ImageButton(activity).apply {
                setImageResource(R.drawable.ic_station_image)
                background = rounded(Color.TRANSPARENT)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                contentDescription = "Change ${station.title} station image"
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener {
                    StationImageDialog.show(
                        activity,
                        station,
                        scope,
                        changed = changed,
                        onOpenSettings = { settings() },
                        host = host
                    )
                }
            },
            LinearLayout.LayoutParams(dp(80), dp(80)).apply { marginStart = dp(16) }
        )

        val removeButton = button("Remove…") {
            chooseStationVisibility(station, onVisibilityChanged)
        }.apply {
            textSize = AutomotiveDesign.BUTTON_TEXT_SP
            minHeight = 0
            background = ripple(AutomotiveDesign.SURFACE, 16)
        }
        fun removeLayout(width: Int) = LinearLayout.LayoutParams(width, dp(48)).apply {
            marginStart = dp(8)
            topMargin = dp(4)
        }
        captions.addView(removeButton, removeLayout(dp(246)))
        captions.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val availableWidth = (right - left - dp(8)).coerceAtLeast(0)
            val buttonWidth = minOf(dp(246), availableWidth)
            if (removeButton.layoutParams.width != buttonWidth) {
                removeButton.layoutParams = removeLayout(buttonWidth)
            }
        }

        row.layoutParams = AbsListView.LayoutParams(-1, dp(128))
        return row
    }

    fun addPlaylist() {
        editPlaylist(null) { changed() }
    }

    private fun editPlaylist(id: String?, saved: () -> Unit) {
        val source = catalog.playlists().firstOrNull { it.id == id }
        showScreen(if (source == null) "Add playlist" else "Edit playlist", "Cancel") { body, dialog ->
            fun input(caption: String, value: String): EditText {
                val label = text(caption, 16f, mutedColor)
                body.addView(label)
                val field = EditText(activity).apply {
                    this.id = View.generateViewId()
                    setText(value)
                    setTextColor(AutomotiveDesign.TEXT)
                    setSingleLine()
                    textSize = if (usesNativeManagementScale) {
                        AutomotiveDesign.LARGE_MANAGEMENT_ACTION_SP
                    } else {
                        18f
                    }
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = rounded(AutomotiveDesign.FIELD, 12)
                }
                label.labelFor = field.id
                val fieldHeight = if (usesNativeManagementScale) {
                    AutomotiveDesign.LARGE_MANAGEMENT_ACTION_HEIGHT_DP
                } else {
                    56
                }
                body.addView(field, LinearLayout.LayoutParams(-1, dp(fieldHeight)).apply {
                    bottomMargin = dp(12)
                })
                return field
            }

            if (source == null) {
                body.addView(
                    button("Use phone", true) { receivePhonePlaylist(saved, dialog) },
                    LinearLayout.LayoutParams(-1, dp(actionHeightDp())).apply {
                        topMargin = dp(12)
                        bottomMargin = dp(8)
                    }
                )
                body.addView(
                    managementText("Scan a QR code to paste a URL or send an M3U.", 24f, 17f, mutedColor)
                )
            }

            val urlField = if (source?.isLocal == true) {
                null
            } else {
                input("M3U playlist URL", source?.url.orEmpty()).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    hint = "https://example.com/stations.m3u"
                    setHintTextColor(mutedColor)
                }
            }
            val nameField = input(
                if (source?.isLocal == true) "Name" else "Name (optional)",
                source?.name.orEmpty()
            ).apply {
                if (source?.isLocal != true) {
                    hint = "Leave blank to use the playlist URL"
                    setHintTextColor(mutedColor)
                }
            }

            if (source?.isLocal == true) {
                body.addView(
                    text(
                        "Saved on device; no remote refresh. Add a hosted M3U as a separate playlist when needed.",
                        17f,
                        mutedColor
                    )
                )
                body.addView(
                    button("Save changes", true) {
                        if (catalog.renameLocalPlaylist(nameField.text.toString().trim(), source.id)) {
                            dialog.dismiss()
                            saved()
                        }
                    },
                    LinearLayout.LayoutParams(-2, dp(actionHeightDp()))
                )
                return@showScreen
            }

            val remoteUrlField = checkNotNull(urlField)
            if (source == null) remoteUrlField.requestFocus()
            val status = text(
                "Test the URL before saving. Existing stations stay available if validation fails.",
                17f,
                mutedColor
            )
            body.addView(status)
            val progress = ProgressBar(activity).apply {
                isIndeterminate = true
                visibility = View.GONE
                indeterminateTintList = ColorStateList.valueOf(accentColor)
                contentDescription = "Checking playlist"
            }
            body.addView(progress, LinearLayout.LayoutParams(dp(40), dp(40)))
            val actions = LinearLayout(activity)
            body.addView(actions)

            val validation = PlaylistValidation()
            lateinit var testButton: TextView
            lateinit var saveButton: TextView

            fun refreshAvailability() {
                val editable = !validation.isWorking
                nameField.isEnabled = editable
                remoteUrlField.isEnabled = editable
                progress.visibility = if (validation.isWorking) View.VISIBLE else View.GONE
                testButton.isEnabled = editable
                testButton.alpha = if (editable) 1f else 0.4f
                saveButton.isEnabled = editable &&
                    validation.acceptedUrl == remoteUrlField.text.toString().trim()
                saveButton.alpha = if (saveButton.isEnabled) 1f else 0.35f
            }

            testButton = button("Test URL") {
                if (validation.isWorking) return@button
                validation.isWorking = true
                status.setTextColor(mutedColor)
                status.text = "Checking playlist…"
                refreshAvailability()

                launchFor(dialog) {
                    try {
                        val candidateUrl = remoteUrlField.text.toString().trim()
                        val stations = catalog.validatePlaylist(candidateUrl)
                        validation.acceptedUrl = candidateUrl
                        status.setTextColor(0xff83d9a3.toInt())
                        status.text =
                            "${stations.size} stations found · Ready to ${if (source == null) "add" else "save"}"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        validation.acceptedUrl = null
                        status.setTextColor(0xfff28585.toInt())
                        val explanation = failure.message?.take(180)
                            ?: "Could not load this playlist. Check the URL or try another M3U."
                        status.text = "$explanation\nYour last good playlist is unchanged."
                    } finally {
                        validation.isWorking = false
                        refreshAvailability()
                    }
                }
            }

            saveButton = button(if (source == null) "Add playlist" else "Save changes", true) {
                if (validation.isWorking ||
                    validation.acceptedUrl != remoteUrlField.text.toString().trim()
                ) {
                    return@button
                }
                validation.isWorking = true
                refreshAvailability()
                status.text = "Saving…"

                launchFor(dialog) {
                    try {
                        catalog.savePlaylist(
                            nameField.text.toString().trim(),
                            validation.acceptedUrl!!,
                            id
                        )
                        dialog.dismiss()
                        saved()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        status.setTextColor(0xfff28585.toInt())
                        status.text = failure.message
                            ?: "Could not save. Your previous playlist is unchanged."
                    } finally {
                        validation.isWorking = false
                        refreshAvailability()
                    }
                }
            }

            actions.addView(
                testButton,
                LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply { marginEnd = dp(12) }
            )
            actions.addView(saveButton, LinearLayout.LayoutParams(-2, dp(actionHeightDp())))
            remoteUrlField.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    validation.acceptedUrl = null
                    refreshAvailability()
                }

                override fun afterTextChanged(s: Editable?) {}
            })
            refreshAvailability()
        }
    }

    private fun chooseStationVisibility(station: RadioStation, updated: () -> Unit) {
        showScreen("Remove from App?", "Cancel") { body, dialog ->
            body.addView(text(station.title, 20f, mutedColor).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })

            fun choice(title: String, explanation: String, action: () -> Unit) {
                val card = column().apply {
                    background = rounded(AutomotiveDesign.FIELD, 20)
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                }
                card.addView(text(title, 27f).apply {
                    setTypeface(null, Typeface.BOLD)
                    ViewCompat.setAccessibilityHeading(this, true)
                })
                card.addView(text(explanation, 21f, mutedColor))
                card.addView(
                    button(title, true, action),
                    LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply { topMargin = dp(10) }
                )
                body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            }

            choice(
                "Hide from All stations",
                "Hide only from All stations. Keep it in this playlist and Favorites. Restore in the app."
            ) {
                catalog.hideFromAll(station)
                dialog.dismiss()
                updated()
            }
            choice(
                "Remove from App",
                "Exclude this stream across all sources and Favorites. Keep exclusion after refresh. " +
                    "Restore in Settings. Source M3Us stay unchanged."
            ) {
                catalog.removeFromApp(station)
                dialog.dismiss()
                updated()
            }
            body.addView(
                text("Both actions affect this app only; source M3Us are unchanged.", 18f, mutedColor)
            )
        }
    }

    private fun restoreStations() {
        var restorationDialog: Dialog? = null

        fun renderRestoration() {
            restorationDialog?.dismiss()
            restorationDialog = showScreen("Hidden and removed stations") { body, owner ->
                body.addView(
                    text(
                        "Restore stations still present in a saved source. Favorites are not added automatically.",
                        17f,
                        mutedColor
                    )
                )
                val exclusions = catalog.restorableStations()
                if (exclusions.isEmpty()) {
                    body.addView(text("No hidden or removed stations.", 20f, mutedColor))
                }
                exclusions.forEach { exclusion ->
                    val station = exclusion.station
                    val row = LinearLayout(activity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = rounded(AutomotiveDesign.CONTROL)
                    }
                    row.addView(
                        stationLogo(station, owner),
                        LinearLayout.LayoutParams(dp(112), dp(112)).apply { marginEnd = dp(12) }
                    )
                    val captions = column()
                    row.addView(captions, LinearLayout.LayoutParams(0, -2, 1f))
                    captions.addView(text(station.title, 23f).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTypeface(null, Typeface.BOLD)
                    })
                    val sourceNames = catalog.exclusionSourceNames(exclusion)
                        .joinToString().ifBlank { "Source unavailable" }
                    val visibilityLabel = if (exclusion.removed) "Removed" else "Hidden"
                    captions.addView(text("$visibilityLabel · $sourceNames", 16f, mutedColor))

                    val canRestore = catalog.canRestoreStation(exclusion)
                    captions.addView(
                        button("Restore", true) {
                            if (catalog.restoreStation(exclusion)) {
                                changed()
                                renderRestoration()
                            }
                        }.apply {
                            isEnabled = canRestore
                            alpha = if (canRestore) 1f else 0.4f
                        },
                        LinearLayout.LayoutParams(-2, dp(actionHeightDp()))
                    )
                    if (!canRestore) {
                        captions.addView(
                            text("Re-add this station's playlist before restoring.", 17f, mutedColor)
                        )
                    }
                    body.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(12)
                    })
                }
            }
        }

        renderRestoration()
    }

    /** Tracks dismissal separately from session creation so late sessions can still be deleted. */
    private class PhoneTransferWork(val client: PhoneTransferClient) {
        var session: TransferSession? = null
        var isClosed = false
            private set

        fun closeScreen() {
            if (isClosed) return
            isClosed = true
            val sessionToDelete = session ?: return

            // Dismissing UI cancels its jobs; deletion gets its own bounded lifetime.
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                withTimeoutOrNull(15_000) {
                    deleteSession(sessionToDelete)
                }
            }
        }

        suspend fun deleteSession(sessionToDelete: TransferSession): Boolean =
            try {
                client.close(sessionToDelete)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The private store retains the session for a later cleanup attempt.
                false
            }
    }

    private fun receivePhonePlaylist(saved: () -> Unit, parentDialog: Dialog) {
        if (BuildConfig.IS_AUTOMOTIVE && !AutomotiveUxGuard.canUseSettings) return
        val configuration = runCatching {
            TransferConfig(
                BuildConfig.PHONE_TRANSFER_API_KEY,
                BuildConfig.PHONE_TRANSFER_DATABASE_URL,
                BuildConfig.PHONE_TRANSFER_HOSTING_URL
            )
        }.getOrNull()

        if (configuration == null) {
            showScreen("Use phone") { body, _ ->
                body.addView(
                    managementText(
                        "Phone transfer is not configured in this build. You can still enter a playlist URL.",
                        28f,
                        20f
                    )
                )
            }
            return
        }

        val transfer = PhoneTransferWork(
            PhoneTransferClient(configuration, PrivateTransferStore(activity, configuration))
        )
        showScreen("Use phone", "Cancel", onClose = transfer::closeScreen) { body, dialog ->
            body.addView(managementText("Scan with your phone camera", 36f, 24f).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val qrImage = ImageView(activity).apply {
                contentDescription = "Scan this QR code to send a playlist"
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            body.addView(qrImage, LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(20)
                bottomMargin = dp(20)
            })
            val status = managementText("Starting phone transfer…", 28f, 20f, mutedColor)
            body.addView(status)
            body.addView(
                managementText(
                    "Then paste a URL or select an M3U file.\nThe code expires after five minutes.",
                    26f,
                    18f,
                    mutedColor
                )
            )

            launchFor(dialog) {
                try {
                    withTimeoutOrNull(15_000) { transfer.client.cleanupKnownSessions() }
                    val session = transfer.client.createSession()
                    transfer.session = session
                    if (transfer.isClosed) {
                        transfer.client.close(session)
                        return@launchFor
                    }

                    qrImage.setImageBitmap(pairingBitmap(session))
                    status.text = "Ready for a playlist from your phone…"
                    when (val result = awaitPhonePayloadWhileStarted(transfer.client, session)) {
                        is TransferPoll.Submitted -> {
                            status.text = "Checking playlist…"
                            val payload = result.payload
                            val stations = withContext(Dispatchers.IO) {
                                if (payload.kind == TransferKind.URL) {
                                    catalog.validatePlaylist(payload.value)
                                } else {
                                    PlaylistLibrary.parseCachedPlaylist(
                                        payload.value,
                                        PlaylistLibrary.LOCAL_SNAPSHOT_URL
                                    )
                                }
                            }
                            val playlistName = payload.name.ifBlank {
                                if (payload.kind == TransferKind.URL) {
                                    PlaylistNames.fromUrl(payload.value, "Playlist")
                                } else {
                                    "Imported playlist"
                                }
                            }
                            confirmPhonePlaylist(
                                body,
                                dialog,
                                parentDialog,
                                transfer,
                                session,
                                payload,
                                playlistName,
                                stations.size,
                                saved
                            )
                        }
                        TransferPoll.Expired -> {
                            status.text = "This code has expired. Start a new session."
                            body.addView(
                                button("New QR code", true) {
                                    dialog.dismiss()
                                    receivePhonePlaylist(saved, parentDialog)
                                },
                                LinearLayout.LayoutParams(-1, dp(actionHeightDp()))
                            )
                        }
                        TransferPoll.Waiting -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    qrImage.setImageDrawable(null)
                    status.text = "Phone transfer could not complete. Existing playlists are unchanged."
                    body.addView(
                        button("Enter URL instead", true) { dialog.dismiss() },
                        LinearLayout.LayoutParams(-1, dp(actionHeightDp()))
                    )
                }
            }
        }
    }

    private suspend fun awaitPhonePayloadWhileStarted(
        client: PhoneTransferClient,
        session: TransferSession
    ): TransferPoll {
        val owner = activity as? LifecycleOwner
            ?: error("Phone transfer requires a lifecycle owner")
        // Stopping cancels the active request. Starting resumes the same unexpired session.
        // first() also removes the lifecycle observer once a terminal result is delivered.
        return channelFlow {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                send(client.awaitPayload(session))
            }
        }.first()
    }

    private suspend fun pairingBitmap(session: TransferSession): Bitmap =
        withContext(Dispatchers.Default) {
            val side = 560
            val matrix = QRCodeWriter().encode(session.pairingUrl, BarcodeFormat.QR_CODE, side, side)
            val pixels = IntArray(side * side) { offset ->
                if (matrix[offset % side, offset / side]) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        }

    private fun confirmPhonePlaylist(
        body: LinearLayout,
        dialog: Dialog,
        parentDialog: Dialog,
        transfer: PhoneTransferWork,
        session: TransferSession,
        payload: TransferPayload,
        playlistName: String,
        stationCount: Int,
        saved: () -> Unit
    ) {
        val panel = (body.parent as? ScrollView)?.parent as? ViewGroup
        val header = panel?.getChildAt(0) as? ViewGroup
        (header?.getChildAt(0) as? TextView)?.text = "Add this playlist?"

        body.removeAllViews()
        body.addView(managementText("Add this playlist?", 36f, 26f).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        body.addView(managementText(playlistName, 36f, 26f))
        body.addView(managementText("$stationCount stations", 32f, 22f))
        val storageDescription = if (payload.kind == TransferKind.URL) {
            "Hosted playlist · updates from its source automatically"
        } else {
            "Saved in the car · this file does not refresh automatically"
        }
        body.addView(managementText(storageDescription, 26f, 18f, mutedColor))
        if (payload.kind == TransferKind.URL) {
            body.addView(managementText(payload.value, 26f, 18f, mutedColor).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
        }

        val importStatus = managementText("Your current playlists stay in the app.", 26f, 18f, mutedColor)
        body.addView(importStatus)
        lateinit var addButton: TextView
        addButton = button("Add playlist", true) {
            if (!addButton.isEnabled || transfer.isClosed) return@button
            if (BuildConfig.IS_AUTOMOTIVE && !AutomotiveUxGuard.canUseSettings) {
                dialog.dismiss()
                return@button
            }
            if (System.currentTimeMillis() >= session.expiresAt) {
                importStatus.text = "Pairing expired. Cancel and start a new QR code."
                return@button
            }

            addButton.isEnabled = false
            importStatus.text = "Adding playlist…"
            launchFor(dialog) {
                try {
                    val imported = if (payload.kind == TransferKind.URL) {
                        catalog.savePlaylist(playlistName, payload.value)
                    } else {
                        catalog.saveLocalPlaylistAsync(playlistName, payload.value)
                    }
                    changed()
                    val transferDeleted = transfer.deleteSession(session)
                    showPhoneImportSuccess(
                        body,
                        panel,
                        dialog,
                        parentDialog,
                        imported.id,
                        stationCount,
                        transferDeleted,
                        saved
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    importStatus.text = "Could not add this playlist. Your existing playlists are unchanged."
                    addButton.isEnabled = true
                }
            }
        }
        body.addView(addButton, LinearLayout.LayoutParams(-1, dp(actionHeightDp())).apply {
            topMargin = dp(20)
        })
    }

    private fun showPhoneImportSuccess(
        body: LinearLayout,
        panel: ViewGroup?,
        dialog: Dialog,
        parentDialog: Dialog,
        importedId: String,
        stationCount: Int,
        transferDeleted: Boolean,
        saved: () -> Unit
    ) {
        val header = panel?.getChildAt(0) as? ViewGroup
        (header?.getChildAt(0) as? TextView)?.text = "Playlist added"

        fun finishImport(openPlaylist: Boolean) {
            dialog.dismiss()
            parentDialog.dismiss()
            saved()
            if (openPlaylist) openSource(importedId) { changed() }
        }

        (header?.getChildAt(1) as? TextView)?.let { done ->
            done.text = "Done"
            refreshDoneAppearance(done)
            done.setOnClickListener { finishImport(false) }
        }
        body.removeAllViews()
        body.addView(managementText("Playlist added", 36f, 26f).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        body.addView(managementText("$stationCount stations are ready.", 32f, 22f))
        val cleanupDescription = if (transferDeleted) {
            "The temporary transfer is deleted."
        } else {
            "Added to the car. Temporary-transfer cleanup will be retried."
        }
        body.addView(managementText(cleanupDescription, 26f, 18f, mutedColor))
        body.addView(
            button("Open playlist", true) { finishImport(true) },
            LinearLayout.LayoutParams(-1, dp(actionHeightDp()))
        )
    }

    private fun refreshPlaylists(updated: () -> Unit = {}) {
        showScreen("Refresh playlists", "Cancel") { body, dialog ->
            val progress = ProgressBar(activity).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(accentColor)
                contentDescription = "Refreshing playlists"
            }
            body.addView(progress, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                topMargin = dp(24)
            })
            val status = text(
                "Refreshing saved sources…\nYour last good stations stay available while this runs.",
                20f,
                mutedColor
            )
            body.addView(status)

            launchFor(dialog) {
                try {
                    catalog.refreshPlaylists(true)
                    changed()
                    status.text = if (catalog.lastRefreshFailureCount > 0) {
                        "${catalog.lastRefreshFailureCount} sources could not refresh. " +
                            "Their last good copies are still available. Check the URL or try again."
                    } else {
                        "Playlists updated. ${catalog.all().size} stations available."
                    }
                    if (catalog.lastRefreshFailureCount > 0) {
                        status.setTextColor(0xfff28585.toInt())
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status.setTextColor(0xfff28585.toInt())
                    status.text = "Refresh failed. Your last good playlists are unchanged. " +
                        "Try again when a connection is available."
                } finally {
                    progress.visibility = View.GONE
                }
                addAction(body, "Done") {
                    dialog.dismiss()
                    updated()
                }
            }
        }
    }

    private fun confirmPlaylistRemoval(id: String, name: String, removed: () -> Unit) {
        showScreen("Remove $name?", "Cancel") { body, dialog ->
            body.addView(
                text(
                    "Stations shared with another playlist stay. Favorites keep their saved stream URL. " +
                        "Current playback continues.",
                    20f,
                    mutedColor
                )
            )
            body.addView(
                button("Remove playlist", true) {
                    catalog.removePlaylist(id)
                    dialog.dismiss()
                    removed()
                },
                LinearLayout.LayoutParams(-2, dp(actionHeightDp())).apply { topMargin = dp(20) }
            )
        }
    }

    private fun chooseStationImage() {
        if (!prefs.onlineArtworkEnabled) {
            StationImageDialog.showDisabled(activity) {}
            return
        }
        showScreen("Station images") { body, _ ->
            (catalog.all() + catalog.starred()).distinctBy { it.channelId }.forEach { station ->
                addAction(body, station.title) {
                    StationImageDialog.show(activity, station, scope, changed, host = host)
                }
            }
        }
    }
}

/** Keeps pixel truncation and font scaling consistent across management surfaces. */
private class ManagementDisplayUnits(private val activity: Activity) {
    private val metrics
        get() = activity.resources.displayMetrics

    fun pixels(valueDp: Int): Int = (valueDp * metrics.density).toInt()

    fun fontScaledHeight(minimumDp: Int): Int =
        ceil(minimumDp * activity.resources.configuration.fontScale)
            .toInt()
            .coerceAtLeast(minimumDp)

    fun windowWidth(fraction: Float): Int = (metrics.widthPixels * fraction).toInt()

    fun windowHeight(fraction: Float): Int = (metrics.heightPixels * fraction).toInt()
}
