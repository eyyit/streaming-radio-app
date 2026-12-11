// SPDX-License-Identifier: Apache-2.0
package com.impostorlabs.streamingradio.automotive

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.playback.StationArtworkStore
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Station artwork previews remain local to the editor until Save image is pressed. */
object StationImageDialog {
    private const val INITIALS_BACKGROUND = 0xff315b64.toInt()
    private val activeEditors = mutableMapOf<Activity, ArtworkEditor>()

    fun handleBack(activity: Activity): Boolean {
        val editor = activeEditors[activity] ?: return false
        editor.dismiss()
        return true
    }

    fun close(activity: Activity) {
        activeEditors[activity]?.dismiss()
    }

    fun show(
        activity: Activity,
        station: RadioStation,
        scope: CoroutineScope,
        changed: () -> Unit = {},
        onOpenSettings: () -> Unit = {},
        host: ViewGroup? = null,
    ) {
        val preferences = AppPreferences(activity)
        val theme = AppearanceTheme.current(activity)
        if (!preferences.onlineArtworkEnabled) {
            showDisabled(activity, onOpenSettings)
            return
        }

        val selection = ArtworkEditorState(StationArtworkStore.isGeneric(activity, station))
        close(activity)
        val editor = ArtworkEditor(activity, station, scope, preferences, theme, changed, host, selection)
        activeEditors[activity] = editor
        editor.present()
    }

    private class ArtworkEditorState(initialGenericChoice: Boolean) {
        val candidates = mutableListOf<StationArtworkStore.ImageCandidate>()
        var candidateIndex = -1
        var genericChosen = initialGenericChoice
        var workInProgress = false
        var isOpen = true
        private var requestRevision = 0

        val hasExplicitChoice: Boolean
            get() = genericChosen || candidateIndex in candidates.indices

        fun newRequest(): Int = ++requestRevision

        fun accepts(request: Int): Boolean = isOpen && request == requestRevision

        fun resetForSearch() {
            workInProgress = true
            candidateIndex = -1
            genericChosen = false
            candidates.clear()
        }

        fun retire() {
            isOpen = false
            requestRevision++
        }
    }

    /** Restores only children that still belong to the original host. */
    private class PreviousScreen(
        private val activity: Activity,
        private val host: ViewGroup?,
    ) {
        private val childVisibility = host?.let { parent ->
            List(parent.childCount) { index ->
                val child = parent.getChildAt(index)
                child to child.visibility
            }
        }.orEmpty()
        private val hostVisibility = host?.visibility
        private val softInputMode = activity.window.attributes.softInputMode

        fun coverWith(content: View) {
            val parent = host ?: return
            childVisibility.forEach { (child, _) -> child.visibility = View.GONE }
            parent.visibility = View.VISIBLE
            parent.addView(content, ViewGroup.LayoutParams(-1, -1))
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }

        fun restoreAfter(content: View) {
            host?.removeView(content)
            childVisibility.forEach { (child, visibility) ->
                if (child.parent === host) child.visibility = visibility
            }
            if (hostVisibility != null) host?.visibility = hostVisibility
            activity.window.setSoftInputMode(softInputMode)
        }
    }

    private class ArtworkEditor(
        private val activity: Activity,
        private val station: RadioStation,
        private val scope: CoroutineScope,
        private val preferences: AppPreferences,
        private val theme: AppearanceTheme.Preset,
        private val changed: () -> Unit,
        private val host: ViewGroup?,
        private val selection: ArtworkEditorState,
    ) {
        private val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
        }
        private val views = EditorViews(activity, station, theme)
        private val previousScreen = PreviousScreen(activity, host)
        private var artworkRequest: Job? = null
        private var previewDecode: Job? = null

        fun present() {
            if (host == null) {
                val availableArea = stableContentBounds(activity)
                dialog.setContentView(views.content)
                dialog.window?.apply {
                    setWindowAnimations(0)
                    setBackgroundDrawableResource(android.R.color.transparent)
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                    setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                }
                dialog.setOnDismissListener { dismiss() }
                dialog.show()
                dialog.window?.setLayout(views.editorWidth, availableArea.height() - pixels(activity, 32))
            } else {
                previousScreen.coverWith(views.content)
            }
            views.content.requestFocus()
            connectActions()
            refreshControls()
            if (selection.genericChosen) describeGenericChoice()
            loadSavedPreview()
        }

        fun dismiss() {
            if (!selection.isOpen) return
            selection.retire()
            artworkRequest?.cancel()
            previewDecode?.cancel()

            val keyboard = activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager
            keyboard?.hideSoftInputFromWindow(views.content.windowToken, 0)
            views.content.clearFocus()
            previousScreen.restoreAfter(views.content)
            if (activeEditors[activity] === this) activeEditors.remove(activity)
            dialog.dismiss()
        }

        private fun connectActions() {
            views.genericOption.setOnClickListener {
                if (!selection.workInProgress) {
                    selection.genericChosen = true
                    previewDecode?.cancel()
                    views.preview.setImageDrawable(null)
                    describeGenericChoice()
                    refreshControls()
                }
            }
            views.previousButton.setOnClickListener { moveCandidate(-1) }
            views.nextButton.setOnClickListener { moveCandidate(1) }
            views.searchButton.setOnClickListener { searchDirectory() }
            views.query.setOnEditorActionListener { _, action, _ ->
                when (action) {
                    EditorInfo.IME_ACTION_SEARCH -> {
                        views.searchButton.performClick()
                        true
                    }
                    else -> false
                }
            }
            views.cancelButton.setOnClickListener { dismiss() }
            views.saveButton.setOnClickListener { saveChoice() }
        }

        private fun refreshControls() {
            val idle = !selection.workInProgress
            views.searchButton.isEnabled = idle
            views.query.isEnabled = idle
            views.genericOption.isEnabled = idle
            views.searchButton.text =
                if (!idle && selection.candidateIndex == -1 && !selection.genericChosen) {
                    "Searching…"
                } else {
                    "Find logos"
                }
            views.genericOption.alpha = if (idle) 1f else .36f
            val canBrowse = idle && selection.candidates.size > 1 && !selection.genericChosen
            views.previousButton.isEnabled = canBrowse
            views.nextButton.isEnabled = canBrowse
            views.saveButton.isEnabled = idle && selection.hasExplicitChoice
            listOf(
                views.searchButton,
                views.previousButton,
                views.nextButton,
                views.saveButton,
            ).forEach { button ->
                button.alpha = if (button.isEnabled) 1f else .36f
            }
            views.loading.visibility = if (idle) View.GONE else View.VISIBLE
            views.genericIndicator.isChecked = selection.genericChosen
            views.genericOption.isSelected = selection.genericChosen
            val selectedDescription = if (selection.genericChosen) "Selected. " else "Not selected. "
            views.genericOption.contentDescription =
                "Use generic image. " + selectedDescription +
                    "Keep initials and stop automatic logo requests. Save image to apply."
            views.genericOption.background = AutomotiveDesign.rippleSurface(
                activity,
                if (selection.genericChosen) AutomotiveDesign.CONTROL else AutomotiveDesign.FIELD,
                radiusDp = 16,
                strokeColor = if (selection.genericChosen) theme.accent else AutomotiveDesign.BORDER,
                strokeWidthDp = if (selection.genericChosen) 2 else 1
            )
        }

        private fun describe(title: String, explanation: String, failed: Boolean = false) {
            views.status.text = title
            views.detail.text = explanation.replace("\n", " ")
            views.detail.contentDescription = explanation
            views.warning.visibility = if (failed) View.VISIBLE else View.GONE
        }

        private fun describeGenericChoice() {
            describe(
                "Generic image selected",
                "No automatic logo searches for this station.\nSearch again whenever you want a logo.",
            )
        }

        private fun describeNoResults() {
            describe("No directory logos found", "Saved image unchanged. Try another search.")
        }

        private fun moveCandidate(offset: Int) {
            if (selection.candidates.isEmpty()) return
            selectCandidate((selection.candidateIndex + offset).mod(selection.candidates.size))
        }

        private fun selectCandidate(index: Int) {
            if (selection.workInProgress || index !in selection.candidates.indices) return
            selection.candidateIndex = index
            selection.genericChosen = false
            val candidate = selection.candidates[index]
            decodePreview(candidate.bytes)
            describe(
                "${index + 1} of ${selection.candidates.size} · ${candidate.name}",
                "Preview only — tap Save image to apply",
            )
            refreshControls()
        }

        private fun decodePreview(bytes: ByteArray?) {
            previewDecode?.cancel()
            previewDecode = scope.launch {
                val bitmap = withContext(ArtworkWorkScheduler.dispatcher) {
                    bytes?.let { BitmapArtworkLoader.decodeBounded(it, 768) }
                }
                if (selection.isOpen && !selection.genericChosen) {
                    views.preview.setImageBitmap(bitmap)
                } else {
                    bitmap?.recycle()
                }
            }
        }

        private fun searchDirectory() {
            if (selection.workInProgress) return
            val searchTerm = views.query.text.toString().trim().ifBlank { station.title }
            val request = selection.newRequest()
            artworkRequest?.cancel()
            previewDecode?.cancel()
            selection.resetForSearch()
            describe(
                "Searching Radio Browser…",
                "Checking the directory for available logos.\nYour saved image stays in place.",
            )
            refreshControls()

            artworkRequest = scope.launch {
                try {
                    val result = StationArtworkStore.searchCandidates(
                        activity,
                        station,
                        searchTerm,
                        onDownloading = {
                            scope.launch {
                                if (selection.accepts(request) && selection.workInProgress) {
                                    describe(
                                        "Loading image previews…",
                                        "Logo links found · downloading previews.\nYour saved image stays until results are ready.",
                                    )
                                }
                            }
                        },
                    )
                    if (!selection.accepts(request)) return@launch
                    selection.workInProgress = false
                    displaySearchResult(result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (selection.accepts(request)) {
                        describe(
                            "Station directory unavailable",
                            "Check your connection, then try Find logos.\nYour saved image is unchanged.",
                        )
                    }
                } finally {
                    if (selection.accepts(request)) {
                        selection.workInProgress = false
                        refreshControls()
                    }
                }
            }
        }

        private fun displaySearchResult(result: StationArtworkStore.CandidateSearch) {
            when (result) {
                is StationArtworkStore.CandidateSearch.Found -> {
                    selection.candidates.addAll(result.images)
                    if (selection.candidates.isEmpty()) describeNoResults() else selectCandidate(0)
                }
                StationArtworkStore.CandidateSearch.NoResults -> describeNoResults()
                StationArtworkStore.CandidateSearch.DirectoryFailed -> describe(
                    "Station directory unavailable",
                    "Check your connection, then try Find logos.\nSaved image unchanged · this is not “no results”.",
                )
                StationArtworkStore.CandidateSearch.DownloadFailed -> describe(
                    "Logo links found, but images failed to load",
                    "No usable previews downloaded.\nTry again or choose a generic station image.",
                )
                StationArtworkStore.CandidateSearch.LowQuality -> {
                    previewDecode?.cancel()
                    views.preview.setImageDrawable(null)
                    describe(
                        "Available logos are too small",
                        "Station logos need at least 512 × 512 pixels.\nTry another name, or use a generic station image.",
                    )
                }
                StationArtworkStore.CandidateSearch.Disabled -> describe(
                    "Station images are turned off",
                    "Enable online artwork in Settings to search.\nYour saved image is unchanged.",
                )
            }
        }

        private fun saveChoice() {
            if (selection.workInProgress || !selection.hasExplicitChoice) return
            val saveGeneric = selection.genericChosen
            val candidate = selection.candidates.getOrNull(selection.candidateIndex)
            val request = selection.newRequest()
            selection.workInProgress = true
            refreshControls()
            describe(
                "Saving this station image…",
                "Keeping your choice on this device.\nThe editor closes after a successful save.",
            )
            artworkRequest = scope.launch {
                val saved = try {
                    if (saveGeneric) {
                        StationArtworkStore.useGeneric(activity, station)
                    } else {
                        candidate != null && StationArtworkStore.useCandidate(activity, station, candidate)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!selection.accepts(request)) return@launch
                selection.workInProgress = false
                if (!saved) {
                    describe(
                        "Could not save this station image",
                        "Your current saved image is unchanged.\nChoose Save image to retry, or Cancel.",
                        failed = true,
                    )
                    refreshControls()
                    return@launch
                }

                withContext(ArtworkWorkScheduler.dispatcher) {
                    activity.getSharedPreferences(AppPreferences.PREFS_NAME, 0).edit()
                        .putLong("station_artwork_revision", System.currentTimeMillis())
                        .commit()
                }
                changed()
                dismiss()
            }
        }

        private fun loadSavedPreview() {
            artworkRequest = scope.launch {
                val savedImage = try {
                    withContext(ArtworkWorkScheduler.dispatcher) {
                        BitmapArtworkLoader.loadStationPreview(
                            activity,
                            SessionMetadataComposer(activity, preferences).stationArtworkUri(station),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (selection.isOpen && selection.candidateIndex == -1 && !selection.genericChosen) {
                    views.preview.setImageDrawable(savedImage)
                }
            }
        }
    }

    private class EditorViews(
        activity: Activity,
        station: RadioStation,
        theme: AppearanceTheme.Preset,
    ) {
        val editorWidth = minOf(pixels(activity, 900), visibleContentBounds(activity).width() - pixels(activity, 32))
            .coerceAtLeast(pixels(activity, 280))
        val preview = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Station image preview"
        }
        val loading = ArtworkLoadingView(activity).apply {
            visibility = View.GONE
            contentDescription = "Loading artwork"
        }
        val previousButton = actionButton(activity, "Previous")
        val nextButton = actionButton(activity, "Next")
        val searchButton = actionButton(activity, "Find logos")
        val cancelButton = actionButton(activity, "Cancel")
        val saveButton = actionButton(activity, "Save image", theme.accent, theme.onAccent)
        val query = EditText(activity).apply {
            setSingleLine(true)
            setText(station.title)
            hint = "Search station name"
            setHintTextColor(AutomotiveDesign.MUTED)
            setTextColor(AutomotiveDesign.TEXT)
            textSize = 21f
            minimumHeight = pixels(activity, 52)
            setPadding(pixels(activity, 16), pixels(activity, 8), pixels(activity, 16), pixels(activity, 8))
            background = AutomotiveDesign.fieldBackground(activity, theme.accent, 14)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            contentDescription = "Search station names"
        }
        val status = textLabel(activity, "Choose a station logo", 20f).apply {
            gravity = Gravity.CENTER
            androidx.core.view.ViewCompat.setAccessibilityLiveRegion(
                this,
                androidx.core.view.ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
            )
        }
        val warning = SaveWarningView(activity).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val detail = textLabel(activity, "Search the station directory, or use initials.", 16f).apply {
            setTextColor(AutomotiveDesign.MUTED)
            gravity = Gravity.CENTER
            androidx.core.view.ViewCompat.setAccessibilityLiveRegion(
                this,
                androidx.core.view.ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
            )
        }
        val genericIndicator = RadioButton(activity).apply {
            isClickable = false
            isFocusable = false
            buttonTintList = ColorStateList.valueOf(theme.accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val genericOption = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = pixels(activity, 60)
            setPadding(pixels(activity, 18), pixels(activity, 8), pixels(activity, 14), pixels(activity, 8))
            background = AutomotiveDesign.rippleSurface(
                activity,
                AutomotiveDesign.FIELD,
                radiusDp = 16,
                strokeColor = AutomotiveDesign.BORDER,
                strokeWidthDp = 1
            )
            isClickable = true
            isFocusable = true
            contentDescription = "Use generic station image. Keep initials; stop automatic logo requests."
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = RadioButton::class.java.name
                    info.isCheckable = true
                    info.isChecked = genericIndicator.isChecked
                }
            }
        }
        val content: FrameLayout

        init {
            listOf(cancelButton, saveButton, searchButton, previousButton, nextButton).forEach { button ->
                button.textSize = AutomotiveDesign.BUTTON_TEXT_SP
                button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                button.maxLines = 1
                button.ellipsize = TextUtils.TruncateAt.END
            }

            val titleColumn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(textLabel(activity, station.title, 25f).apply { minimumHeight = pixels(activity, 30) }, LinearLayout.LayoutParams(-1, -2))
                addView(textLabel(activity, "Station image", 14f).apply { minimumHeight = pixels(activity, 20) }, LinearLayout.LayoutParams(-1, -2))
            }
            cancelButton.minWidth = pixels(activity, 102)
            saveButton.minWidth = pixels(activity, 168)
            searchButton.minWidth = pixels(activity, 180)
            val headerRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = pixels(activity, 52)
                addView(cancelButton, LinearLayout.LayoutParams(-2, pixels(activity, 52)))
                addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    leftMargin = pixels(activity, 24)
                    rightMargin = pixels(activity, 16)
                })
                addView(saveButton, LinearLayout.LayoutParams(-2, pixels(activity, 52)))
            }
            val searchRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(query, LinearLayout.LayoutParams(0, -2, 1f))
                addView(searchButton, LinearLayout.LayoutParams(-2, pixels(activity, 52)).apply {
                    leftMargin = pixels(activity, 16)
                })
            }
            val artworkFrame = FrameLayout(activity).apply {
                background = roundedSurface(activity, INITIALS_BACKGROUND, 20)
                clipToOutline = true
                addView(StationInitialsView(activity, station.title).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(-1, -1))
                addView(preview, FrameLayout.LayoutParams(-1, -1))
                addView(
                    loading,
                    FrameLayout.LayoutParams(pixels(activity, 19), pixels(activity, 19), Gravity.END or Gravity.BOTTOM).apply {
                        rightMargin = pixels(activity, 10)
                        bottomMargin = pixels(activity, 10)
                    },
                )
            }
            val statusRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER
                minimumHeight = pixels(activity, 28)
                addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                addView(warning, LinearLayout.LayoutParams(pixels(activity, 24), pixels(activity, 24)).apply {
                    leftMargin = pixels(activity, 8)
                })
            }
            val browseRow = LinearLayout(activity).apply {
                addView(previousButton, LinearLayout.LayoutParams(0, pixels(activity, 52), 1f))
                addView(nextButton, LinearLayout.LayoutParams(0, pixels(activity, 52), 1f).apply {
                    leftMargin = pixels(activity, 12)
                })
            }
            val genericCaption = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(textLabel(activity, "Use generic image", 22f))
                addView(
                    textLabel(activity, "Keep initials and stop automatic logo requests", 15f).apply {
                        setTextColor(AutomotiveDesign.MUTED)
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            }
            genericOption.addView(genericCaption, LinearLayout.LayoutParams(0, -2, 1f))
            genericOption.addView(genericIndicator, LinearLayout.LayoutParams(pixels(activity, 32), pixels(activity, 48)))

            val previewSize = minOf(pixels(activity, 340), editorWidth - pixels(activity, 56))
            val scrollingBody = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, pixels(activity, 30), 0, 0)
                addView(artworkFrame, LinearLayout.LayoutParams(previewSize, previewSize))
                addView(statusRow, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = pixels(activity, 10)
                })
                addView(detail.apply { minimumHeight = pixels(activity, 26) }, LinearLayout.LayoutParams(-1, -2))
                addView(browseRow, LinearLayout.LayoutParams(previewSize, pixels(activity, 52)).apply {
                    topMargin = pixels(activity, 10)
                })
                addView(genericOption, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = pixels(activity, 14)
                })
            }
            val bodyScroll = ScrollView(activity).apply {
                isFillViewport = false
                addView(scrollingBody, FrameLayout.LayoutParams(-1, -2))
            }
            val editorPanel = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pixels(activity, 28), pixels(activity, 16), pixels(activity, 28), pixels(activity, 14))
                background = roundedSurface(activity, AutomotiveDesign.SURFACE, 28)
                clipToOutline = true
                addView(headerRow, LinearLayout.LayoutParams(-1, -2))
                addView(searchRow, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = pixels(activity, 24)
                })
                // The header and query stay available while the preview body scrolls.
                addView(bodyScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            content = FrameLayout(activity).apply {
                setPadding(pixels(activity, 20), pixels(activity, 16), pixels(activity, 20), pixels(activity, 16))
                setBackgroundColor(AutomotiveDesign.CANVAS)
                isClickable = true
                isFocusableInTouchMode = true
                addView(editorPanel, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    fun showDisabled(activity: Activity, onOpenSettings: () -> Unit) {
        val theme = AppearanceTheme.current(activity)
        val notice = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
        }
        val heading = textLabel(activity, "Station images are turned off", 24f, bold = true).apply {
            maxWidth = minOf(pixels(activity, 676), visibleContentBounds(activity).width() - pixels(activity, 32)) - pixels(activity, 96)
        }
        val headingRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading, LinearLayout.LayoutParams(-2, -2))
            addView(SaveWarningView(activity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(pixels(activity, 24), pixels(activity, 24)).apply {
                leftMargin = pixels(activity, 12)
            })
        }
        val explanation = textLabel(
            activity,
            "Enable online artwork in Settings to change station images.\nYour saved image is unchanged.",
            17f,
        ).apply {
            setLineSpacing(pixels(activity, 8).toFloat(), 1f)
            minLines = 2
            maxLines = 4
            ellipsize = null
        }
        val dismissButton = actionButton(activity, "OK").apply {
            setOnClickListener { notice.dismiss() }
        }
        val settingsButton = actionButton(activity, "Open Settings", theme.accent, theme.onAccent).apply {
            setOnClickListener {
                notice.dismiss()
                onOpenSettings()
            }
        }
        val actionRow = LinearLayout(activity).apply {
            addView(dismissButton, LinearLayout.LayoutParams(0, pixels(activity, 52), 1f))
            addView(settingsButton, LinearLayout.LayoutParams(0, pixels(activity, 52), 1f).apply {
                leftMargin = pixels(activity, 16)
            })
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pixels(activity, 30), pixels(activity, 20), pixels(activity, 30), pixels(activity, 32))
            addView(headingRow)
            addView(explanation, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = pixels(activity, 16)
            })
            addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = pixels(activity, 40)
            })
        }
        prepareNoticeWindow(
            activity,
            notice,
            panel,
            minOf(pixels(activity, 676), visibleContentBounds(activity).width() - pixels(activity, 32)),
        )
        notice.show()
    }

    private fun prepareNoticeWindow(activity: Activity, dialog: Dialog, content: View, width: Int) {
        val contentBounds = stableContentBounds(activity)
        val heightLimit = (contentBounds.height() - pixels(activity, 32)).coerceAtLeast(pixels(activity, 120))
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val boundedHeight = View.MeasureSpec.makeMeasureSpec(heightLimit, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, boundedHeight)
            }
        }.apply {
            isFillViewport = false
            background = roundedSurface(activity, AutomotiveDesign.SURFACE, 28, AutomotiveDesign.BORDER)
            clipToOutline = true
            addView(content, FrameLayout.LayoutParams(-1, -2))
        }
        dialog.setContentView(scroll)
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightLimit, View.MeasureSpec.AT_MOST),
        )
        val topOffset = ((contentBounds.height() - scroll.measuredHeight) / 2).coerceAtLeast(0)
        dialog.window?.apply {
            setWindowAnimations(0)
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.72f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            // A fixed top offset preserves the initial position when the keyboard appears.
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = topOffset }
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun stableContentBounds(activity: Activity): Rect {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return visibleContentBounds(activity)
        val windowMetrics = activity.windowManager.currentWindowMetrics
        val reservedInsets = windowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        return Rect(windowMetrics.bounds).apply {
            left += reservedInsets.left
            top += reservedInsets.top
            right -= reservedInsets.right
            bottom -= reservedInsets.bottom
        }
    }

    private fun visibleContentBounds(activity: Activity): Rect {
        val bounds = Rect()
        activity.window.decorView.getWindowVisibleDisplayFrame(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            val metrics = activity.resources.displayMetrics
            bounds.set(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        return bounds
    }

    private fun textLabel(
        activity: Activity,
        value: String,
        size: Float,
        bold: Boolean = false,
    ): TextView = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(AutomotiveDesign.TEXT)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private fun actionButton(
        activity: Activity,
        value: String,
        color: Int = AutomotiveDesign.CONTROL,
        foreground: Int = AutomotiveDesign.TEXT,
    ): Button = Button(activity).apply {
        text = value
        textSize = AutomotiveDesign.BUTTON_TEXT_SP
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        setTextColor(foreground)
        minWidth = 0
        minimumWidth = 0
        minHeight = pixels(activity, 48)
        minimumHeight = pixels(activity, 48)
        setPadding(pixels(activity, 12), pixels(activity, 4), pixels(activity, 12), pixels(activity, 4))
        val isAccent = color != AutomotiveDesign.CONTROL
        val outline = if (color == AutomotiveDesign.CONTROL) AutomotiveDesign.BORDER else null
        background = AutomotiveDesign.rippleSurface(
            activity,
            color,
            radiusDp = 22,
            strokeColor = outline,
            strokeWidthDp = 1,
            darkRipple = isAccent
        )
    }

    /** Both editor surfaces and their drawables use the activity's display density. */
    private fun pixels(activity: Activity, valueDp: Int): Int =
        AutomotiveDesign.dp(activity, valueDp)

    private fun roundedSurface(
        activity: Activity,
        color: Int,
        radiusDp: Int,
        border: Int? = null
    ): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = pixels(activity, radiusDp).toFloat()
            if (border != null) setStroke(pixels(activity, 1).coerceAtLeast(1), border)
        }

    private class StationInitialsView(activity: Activity, stationName: String) : View(activity) {
        private val letters = stationName.split(Regex("\\s+"))
            .mapNotNull { word -> word.firstOrNull { character -> character.isLetter() } }
            .take(2)
            .joinToString("")
            .uppercase()
            .ifBlank { "FM" }
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(INITIALS_BACKGROUND)
            brush.color = 0x14ffffff
            canvas.drawCircle(width * .8f, height * .1f, width * .26f, brush)
            placeInitials(canvas)
        }

        private fun placeInitials(canvas: Canvas) {
            brush.color = Color.WHITE
            brush.textAlign = Paint.Align.CENTER
            brush.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            brush.textSize = width * .29f
            val centerX = width / 2f
            val baseline = height / 2f - (brush.ascent() + brush.descent()) / 2
            canvas.drawText(letters, centerX, baseline, brush)
        }
    }

    private class SaveWarningView(activity: Activity) : View(activity) {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
        private val outline = Path().apply {
            moveTo(12f, 3f)
            lineTo(22f, 21f)
            lineTo(2f, 21f)
            close()
        }

        init {
            contentDescription = "Warning"
        }

        override fun onDraw(canvas: Canvas) {
            val savedCanvas = canvas.save()
            canvas.scale(width / 24f, height / 24f)

            brush.style = Paint.Style.FILL
            brush.color = 0xfffa5665.toInt()
            canvas.drawPath(outline, brush)

            brush.style = Paint.Style.STROKE
            brush.strokeWidth = 1.3f
            brush.strokeJoin = Paint.Join.ROUND
            brush.color = 0xffff8d98.toInt()
            canvas.drawPath(outline, brush)

            brush.color = Color.WHITE
            brush.strokeWidth = 2f
            brush.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(12f, 8f, 12f, 14f, brush)
            brush.style = Paint.Style.FILL
            canvas.drawCircle(12f, 17.5f, 1.1f, brush)
            canvas.restoreToCount(savedCanvas)
        }
    }
}
