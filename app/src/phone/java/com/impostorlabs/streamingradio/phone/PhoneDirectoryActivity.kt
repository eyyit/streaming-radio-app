/*
 * Copyright Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.CodecFilter
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryFilter
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryStation
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.IcyProbeOutcome
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.SortOrder
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.StationSearchOutcome
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.StationCatalog
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** On-demand public radio directory browser backed by radio-browser.info (CC0). */
@OptIn(UnstableApi::class)
class PhoneDirectoryActivity : AppCompatActivity() {
    private val catalogStore by lazy { StationCatalog.get(applicationContext) }

    private lateinit var targetPlaylistButton: Button
    private lateinit var searchInput: EditText
    private lateinit var filterButton: Button
    private lateinit var chipRow: LinearLayout
    private lateinit var activeFilterSummary: Button
    private lateinit var loadingBar: ProgressBar
    private lateinit var statusContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var retryButton: Button
    private lateinit var stationList: RecyclerView
    private lateinit var adapter: DirectoryAdapter

    private var activeFilter: DirectoryFilter = DirectoryFilter.POPULAR
    private var codecFilter: CodecFilter = CodecFilter.ANY
    private var minBitrateKbps: Int = 0
    private var sortOrder: SortOrder = SortOrder.POPULAR
    private var targetSourceId: String? = null
    private var draftPlaylistName: String? = null
    private var restoredQuery: String = ""
    private var pendingScrollPosition: Int = 0
    private var searchJob: Job? = null
    private var previewPlayer: ExoPlayer? = null
    private var previewingStreamUrl: String? = null
    private val pendingMutations = mutableSetOf<String>()
    private val icyProbeCache = mutableMapOf<String, IcyProbeOutcome>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = PhoneUi.CANVAS

        if (savedInstanceState != null) {
            savedInstanceState.getString(STATE_ACTIVE_FILTER)?.let { savedId ->
                DirectoryFilter.values().firstOrNull { it.id == savedId }?.let {
                    activeFilter = it
                }
            }
            savedInstanceState.getString(STATE_CODEC_FILTER)?.let { savedCodec ->
                CodecFilter.values().firstOrNull { it.id == savedCodec }?.let {
                    codecFilter = it
                }
            }
            savedInstanceState.getString(STATE_SORT_ORDER)?.let { savedSort ->
                SortOrder.values().firstOrNull { it.id == savedSort }?.let {
                    sortOrder = it
                }
            }
            minBitrateKbps = savedInstanceState.getInt(STATE_MIN_BITRATE, 0).coerceAtLeast(0)
            targetSourceId = savedInstanceState.getString(STATE_TARGET_SOURCE_ID)
            draftPlaylistName = savedInstanceState.getString(STATE_DRAFT_PLAYLIST_NAME)
            restoredQuery = savedInstanceState.getString(STATE_SEARCH_QUERY).orEmpty()
            pendingScrollPosition = savedInstanceState.getInt(STATE_SCROLL_POSITION, 0)
        } else {
            val requestedSourceId = intent.getStringExtra(EXTRA_TARGET_SOURCE_ID)?.trim().orEmpty()
            if (requestedSourceId.isNotEmpty() &&
                catalogStore.playlists().any { it.id == requestedSourceId && it.isLocal }
            ) {
                targetSourceId = requestedSourceId
            }
        }

        buildScreen()
        runSearch(immediate = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(window.decorView)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ACTIVE_FILTER, activeFilter.id)
        outState.putString(STATE_CODEC_FILTER, codecFilter.id)
        outState.putString(STATE_SORT_ORDER, sortOrder.id)
        outState.putInt(STATE_MIN_BITRATE, minBitrateKbps)
        outState.putString(STATE_TARGET_SOURCE_ID, targetSourceId)
        outState.putString(STATE_DRAFT_PLAYLIST_NAME, draftPlaylistName)
        if (::searchInput.isInitialized) {
            outState.putString(STATE_SEARCH_QUERY, searchInput.text?.toString().orEmpty())
        }
        if (::stationList.isInitialized) {
            val lm = stationList.layoutManager as? LinearLayoutManager
            outState.putInt(
                STATE_SCROLL_POSITION,
                lm?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (::targetPlaylistButton.isInitialized) {
            updateTargetPlaylistBar()
        }
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
    }

    override fun onStop() {
        stopPreview()
        super.onStop()
    }

    override fun onDestroy() {
        stopPreview()
        super.onDestroy()
    }

    private fun buildScreen() {
        val theme = AppearanceTheme.current(this)
        val root = PhoneUi.column(this).apply {
            setBackgroundColor(PhoneUi.CANVAS)
        }

        val content = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }

        val header = PhoneUi.row(this)
        header.addView(
            PhoneUi.heading(this, getString(R.string.phone_directory_title)),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        header.addView(
            PhoneUi.button(this, getString(R.string.phone_settings_done), primary = true) {
                finish()
            }.apply {
                tag = "phone_directory_done"
                setTextColor(theme.onAccent)
            }
        )
        content.addView(header)
        content.addView(PhoneUi.gap(this, 10))

        val targetRow = PhoneUi.row(this)
        targetPlaylistButton = Button(this).apply {
            tag = "phone_directory_target_playlist"
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextColor(PhoneUi.TEXT)
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(PhoneUi.SURFACE)
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), PhoneUi.CONTROL)
            }
            setOnClickListener {
                hideKeyboard()
                showTargetPlaylistDialog(focusNewInput = false)
            }
        }
        targetRow.addView(
            targetPlaylistButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(8)
            }
        )
        val newPlaylistButton = Button(this).apply {
            tag = "phone_directory_new_playlist"
            text = "+ New"
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextColor(PhoneUi.TEXT)
            backgroundTintList = null
            background = PhoneUi.shape(this@PhoneDirectoryActivity, PhoneUi.CONTROL, 22)
            setOnClickListener {
                hideKeyboard()
                showTargetPlaylistDialog(focusNewInput = true)
            }
        }
        targetRow.addView(newPlaylistButton, LinearLayout.LayoutParams(-2, -2))
        content.addView(targetRow, LinearLayout.LayoutParams(-1, -2))
        updateTargetPlaylistBar()
        content.addView(PhoneUi.gap(this, 10))

        val searchRow = PhoneUi.row(this)
        val clearSearchBtn = PhoneUi.icon(
            this,
            R.drawable.phone_ic_close,
            getString(R.string.phone_directory_clear_search),
            size = 48
        ).apply {
            visibility = if (restoredQuery.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                searchInput.setText("")
                runSearch(immediate = true)
            }
        }
        searchInput = EditText(this).apply {
            tag = "phone_directory_search"
            hint = getString(R.string.phone_directory_search_hint)
            contentDescription = getString(R.string.phone_directory_search_hint)
            setTextColor(PhoneUi.TEXT)
            setHintTextColor(PhoneUi.MUTED)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(4), dp(10))
            background = null
            setOnEditorActionListener { _, actionId, event ->
                val isSearchOrEnter = actionId == EditorInfo.IME_ACTION_SEARCH ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isSearchOrEnter) {
                    hideKeyboard()
                    runSearch(immediate = true)
                    true
                } else {
                    false
                }
            }
            if (restoredQuery.isNotEmpty()) {
                setText(restoredQuery)
                setSelection(restoredQuery.length)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    clearSearchBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    runSearch(immediate = false)
                }
            })
        }
        val searchBox = PhoneUi.row(this).apply {
            minimumHeight = dp(48)
            background = PhoneUi.fieldBackground(this@PhoneDirectoryActivity, theme.accent, 12)
            addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearSearchBtn)
        }
        searchRow.addView(
            searchBox,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(8)
            }
        )
        filterButton = Button(this).apply {
            tag = "phone_directory_filter_btn"
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            backgroundTintList = null
            setOnClickListener {
                hideKeyboard()
                showFilterDialog()
            }
        }
        searchRow.addView(filterButton, LinearLayout.LayoutParams(-2, -2))
        content.addView(searchRow, LinearLayout.LayoutParams(-1, -2))
        content.addView(PhoneUi.gap(this, 10))

        chipRow = PhoneUi.row(this)
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        renderFilterChips()
        content.addView(chipScroll, LinearLayout.LayoutParams(-1, -2))

        activeFilterSummary = Button(this).apply {
            tag = "phone_directory_active_filters"
            textSize = 12.5f
            isAllCaps = false
            includeFontPadding = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            backgroundTintList = null
            visibility = View.GONE
            setOnClickListener {
                codecFilter = CodecFilter.ANY
                minBitrateKbps = 0
                sortOrder = SortOrder.POPULAR
                updateFilterControls()
                runSearch(immediate = true)
            }
        }
        content.addView(
            activeFilterSummary,
            LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(8)
            }
        )
        updateFilterControls()
        content.addView(PhoneUi.gap(this, 10))

        val bodyFrame = FrameLayout(this)

        adapter = DirectoryAdapter()
        stationList = RecyclerView(this).apply {
            tag = "phone_directory_list"
            layoutManager = LinearLayoutManager(this@PhoneDirectoryActivity)
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
            adapter = this@PhoneDirectoryActivity.adapter
        }
        bodyFrame.addView(stationList, FrameLayout.LayoutParams(-1, -1))

        loadingBar = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(theme.accent)
            visibility = View.GONE
        }
        bodyFrame.addView(
            loadingBar,
            FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
        )

        statusContainer = PhoneUi.column(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
            visibility = View.GONE
        }
        statusText = PhoneUi.text(this, "", 15f, muted = true).apply {
            gravity = Gravity.CENTER
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        statusContainer.addView(statusText)
        statusContainer.addView(PhoneUi.gap(this, 12))
        retryButton = PhoneUi.button(this, getString(R.string.phone_directory_retry), primary = false) {
            runSearch(immediate = true)
        }.apply {
            visibility = View.GONE
        }
        statusContainer.addView(retryButton, LinearLayout.LayoutParams(-2, -2))
        bodyFrame.addView(statusContainer, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        content.addView(bodyFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(PhoneUi.gap(this, 8))

        val footer = PhoneUi.text(
            this,
            getString(R.string.phone_directory_attribution),
            12f,
            muted = true
        ).apply {
            gravity = Gravity.CENTER
        }
        content.addView(footer)

        val screenWidthDp = resources.configuration.screenWidthDp
        val contentWidth = if (screenWidthDp > PhoneUi.MAX_CONTENT_WIDTH_DP) {
            dp(PhoneUi.MAX_CONTENT_WIDTH_DP)
        } else {
            LinearLayout.LayoutParams.MATCH_PARENT
        }
        root.addView(
            content,
            LinearLayout.LayoutParams(contentWidth, -1).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, maxOf(safeArea.bottom, ime.bottom))
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private fun activeTargetName(): String {
        val currentId = targetSourceId
        if (!currentId.isNullOrBlank()) {
            val source = catalogStore.playlists().firstOrNull { it.id == currentId && it.isLocal }
            if (source != null) return source.name
            targetSourceId = null
        }
        val draft = draftPlaylistName?.trim().orEmpty()
        if (draft.isNotEmpty()) return draft
        return PlaylistLibrary.DIRECTORY_COLLECTION_NAME
    }

    private fun updateTargetPlaylistBar() {
        val name = activeTargetName()
        targetPlaylistButton.text = "Adding to: $name ▾"
    }

    private fun activeFilterCount(): Int =
        (if (minBitrateKbps > 0) 1 else 0) +
            (if (codecFilter != CodecFilter.ANY) 1 else 0) +
            (if (sortOrder != SortOrder.POPULAR) 1 else 0)

    private fun updateFilterControls() {
        val theme = AppearanceTheme.current(this)
        val count = activeFilterCount()
        if (count > 0) {
            filterButton.text = "Filter ($count)"
            filterButton.setTextColor(theme.onAccent)
            filterButton.background = PhoneUi.shape(this, theme.accent, 12)

            val parts = ArrayList<String>(3)
            if (codecFilter != CodecFilter.ANY) parts += codecFilter.label
            if (minBitrateKbps > 0) parts += "${minBitrateKbps}k+"
            if (sortOrder == SortOrder.BITRATE) parts += "Quality ↓"
            activeFilterSummary.text = "${parts.joinToString(" · ")}  ✕"
            activeFilterSummary.setTextColor(theme.accent)
            activeFilterSummary.background = GradientDrawable().apply {
                setColor(PhoneUi.FIELD)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), theme.accent)
            }
            activeFilterSummary.visibility = View.VISIBLE
        } else {
            filterButton.text = "Filter"
            filterButton.setTextColor(PhoneUi.TEXT)
            filterButton.background = PhoneUi.shape(this, PhoneUi.CONTROL, 12)
            activeFilterSummary.visibility = View.GONE
        }
    }

    private fun showTargetPlaylistDialog(focusNewInput: Boolean) {
        val theme = AppearanceTheme.current(this)
        val localPlaylists = catalogStore.playlists().filter { it.isLocal }
        val hasDirectorySource = localPlaylists.any { it.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL }
        val currentId = targetSourceId
        val currentDraft = draftPlaylistName?.trim().orEmpty()

        val container = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        var dialog: AlertDialog? = null

        fun addPlaylistOption(
            label: String,
            count: Int,
            selected: Boolean,
            onSelect: () -> Unit
        ) {
            val row = PhoneUi.row(this).apply {
                minimumHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = PhoneUi.shape(
                    this@PhoneDirectoryActivity,
                    if (selected) PhoneUi.CONTROL else Color.TRANSPARENT,
                    12
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onSelect()
                    updateTargetPlaylistBar()
                    adapter.notifyDataSetChanged()
                    dialog?.dismiss()
                }
            }
            val indicator = PhoneUi.text(
                this,
                if (selected) "●" else "○",
                16f
            ).apply {
                setTextColor(if (selected) theme.accent else PhoneUi.MUTED)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginEnd = dp(12)
                }
            }
            val title = PhoneUi.text(
                this,
                "$label ($count)",
                15f
            ).apply {
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(indicator)
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            container.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(4)
            })
        }

        if (!hasDirectorySource) {
            addPlaylistOption(
                label = PlaylistLibrary.DIRECTORY_COLLECTION_NAME,
                count = 0,
                selected = currentId == null && currentDraft.isEmpty()
            ) {
                targetSourceId = null
                draftPlaylistName = null
            }
        }
        if (currentId == null && currentDraft.isNotEmpty()) {
            addPlaylistOption(
                label = currentDraft,
                count = 0,
                selected = true
            ) {
                targetSourceId = null
                draftPlaylistName = currentDraft
            }
        }
        for (source in localPlaylists) {
            val isDefaultDirSelected = currentId == null &&
                currentDraft.isEmpty() &&
                source.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL
            val selected = currentId == source.id || isDefaultDirSelected
            addPlaylistOption(
                label = source.name,
                count = catalogStore.sourceStations(source.id).size,
                selected = selected
            ) {
                targetSourceId = source.id
                draftPlaylistName = null
            }
        }

        container.addView(PhoneUi.gap(this, 8))
        container.addView(PhoneUi.divider(this))
        container.addView(PhoneUi.gap(this, 10))
        container.addView(
            PhoneUi.text(this, "+ New playlist", 14f, muted = true).apply {
                setTypeface(typeface, Typeface.BOLD)
            }
        )
        container.addView(PhoneUi.gap(this, 8))

        val newNameRow = PhoneUi.row(this)
        val newNameInput = EditText(this).apply {
            tag = "phone_directory_new_playlist_input"
            hint = "e.g. Classical, Workout"
            setTextColor(PhoneUi.TEXT)
            setHintTextColor(PhoneUi.MUTED)
            textSize = 15f
            isSingleLine = true
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(PhoneUi.FIELD)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFF778390.toInt())
            }
        }
        val createBtn = Button(this).apply {
            tag = "phone_directory_create_playlist_btn"
            text = "Use"
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(theme.onAccent)
            backgroundTintList = null
            background = PhoneUi.shape(this@PhoneDirectoryActivity, theme.accent, 10)
            setOnClickListener {
                val entered = newNameInput.text?.toString()?.trim().orEmpty()
                if (entered.isEmpty()) {
                    Toast.makeText(
                        this@PhoneDirectoryActivity,
                        "Enter a playlist name",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                val matchingLocal = catalogStore.playlists().firstOrNull {
                    it.isLocal && it.name.equals(entered, ignoreCase = true)
                }
                if (matchingLocal != null) {
                    targetSourceId = matchingLocal.id
                    draftPlaylistName = null
                } else {
                    targetSourceId = null
                    draftPlaylistName = entered.take(60)
                }
                updateTargetPlaylistBar()
                adapter.notifyDataSetChanged()
                dialog?.dismiss()
            }
        }
        newNameRow.addView(
            newNameInput,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(8)
            }
        )
        newNameRow.addView(createBtn, LinearLayout.LayoutParams(-2, -2))
        container.addView(newNameRow, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply { addView(container) }
        dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle("Add to playlist")
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()

        if (focusNewInput) {
            newNameInput.requestFocus()
        }
    }

    private fun showFilterDialog() {
        val theme = AppearanceTheme.current(this)
        var pendingBitrate = minBitrateKbps
        var pendingCodec = codecFilter
        var pendingSort = sortOrder

        val container = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        val bitrateViews = ArrayList<Pair<Int, Button>>()
        val codecViews = ArrayList<Pair<CodecFilter, Button>>()
        val sortViews = ArrayList<Pair<SortOrder, Button>>()

        fun stylePill(btn: Button, selected: Boolean) {
            btn.setTextColor(if (selected) theme.onAccent else PhoneUi.TEXT)
            btn.background = if (selected) {
                PhoneUi.shape(this, theme.accent, 20)
            } else {
                GradientDrawable().apply {
                    setColor(PhoneUi.FIELD)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), PhoneUi.CONTROL)
                }
            }
        }

        fun makePill(label: String, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                textSize = 13.5f
                isAllCaps = false
                includeFontPadding = false
                minHeight = dp(42)
                minimumHeight = dp(42)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                backgroundTintList = null
                setOnClickListener { onClick() }
            }

        fun addChipRows(rows: List<List<Button>>) {
            rows.forEachIndexed { rowIdx, buttons ->
                val line = PhoneUi.row(this)
                buttons.forEachIndexed { idx, btn ->
                    line.addView(
                        btn,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            if (idx > 0) marginStart = dp(8)
                        }
                    )
                }
                container.addView(
                    line,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (rowIdx > 0) topMargin = dp(8)
                    }
                )
            }
        }

        fun refreshSelections() {
            bitrateViews.forEach { (value, btn) -> stylePill(btn, value == pendingBitrate) }
            codecViews.forEach { (value, btn) -> stylePill(btn, value == pendingCodec) }
            sortViews.forEach { (value, btn) -> stylePill(btn, value == pendingSort) }
        }

        container.addView(PhoneUi.text(this, "Minimum bitrate", 14f, muted = true))
        container.addView(PhoneUi.gap(this, 8))
        val bitrateOptions = listOf(0 to "Any", 128 to "128k+", 192 to "192k+", 256 to "256k+", 320 to "320k+")
        val bitrateButtons = bitrateOptions.map { (kbps, label) ->
            val btn = makePill(label) {
                pendingBitrate = kbps
                refreshSelections()
            }.apply { tag = "phone_directory_bitrate_$kbps" }
            bitrateViews += kbps to btn
            btn
        }
        addChipRows(listOf(bitrateButtons.take(3), bitrateButtons.drop(3)))

        container.addView(PhoneUi.gap(this, 16))
        container.addView(PhoneUi.text(this, "Codec", 14f, muted = true))
        container.addView(PhoneUi.gap(this, 8))
        val codecButtons = CodecFilter.values().map { codec ->
            val btn = makePill(codec.label) {
                pendingCodec = codec
                refreshSelections()
            }.apply { tag = "phone_directory_codec_${codec.id}" }
            codecViews += codec to btn
            btn
        }
        addChipRows(listOf(codecButtons.take(3), codecButtons.drop(3)))

        container.addView(PhoneUi.gap(this, 16))
        container.addView(PhoneUi.text(this, "Sort by", 14f, muted = true))
        container.addView(PhoneUi.gap(this, 8))
        val sortButtons = SortOrder.values().map { order ->
            val btn = makePill(order.label) {
                pendingSort = order
                refreshSelections()
            }.apply { tag = "phone_directory_sort_${order.id}" }
            sortViews += order to btn
            btn
        }
        addChipRows(listOf(sortButtons))

        refreshSelections()

        val scroll = ScrollView(this).apply { addView(container) }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle("Filter & sort")
            .setView(scroll)
            .setNeutralButton("Reset") { _, _ ->
                minBitrateKbps = 0
                codecFilter = CodecFilter.ANY
                sortOrder = SortOrder.POPULAR
                updateFilterControls()
                runSearch(immediate = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Apply") { _, _ ->
                minBitrateKbps = pendingBitrate
                codecFilter = pendingCodec
                sortOrder = pendingSort
                updateFilterControls()
                runSearch(immediate = true)
            }
            .show()
    }

    private fun renderFilterChips() {
        val theme = AppearanceTheme.current(this)
        chipRow.removeAllViews()
        DirectoryFilter.values().forEachIndexed { index, filter ->
            val selected = filter == activeFilter
            val chip = Button(this).apply {
                tag = "phone_directory_chip_${filter.id}"
                text = filter.label
                textSize = 14f
                isAllCaps = false
                includeFontPadding = false
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                isSelected = selected
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setTextColor(if (selected) theme.onAccent else PhoneUi.TEXT)
                backgroundTintList = null
                background = PhoneUi.rippleSurface(
                    this@PhoneDirectoryActivity,
                    if (selected) theme.accent else PhoneUi.SURFACE,
                    radius = 24,
                    darkRipple = selected
                )
                setOnClickListener {
                    hideKeyboard()
                    if (activeFilter != filter) {
                        activeFilter = filter
                        renderFilterChips()
                        runSearch(immediate = true)
                    }
                }
            }
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index > 0) marginStart = dp(8)
                }
            )
        }
    }

    private fun runSearch(immediate: Boolean) {
        searchJob?.cancel()
        val query = if (::searchInput.isInitialized) searchInput.text?.toString().orEmpty().trim() else ""
        val filter = activeFilter
        val codec = codecFilter
        val minBitrate = minBitrateKbps
        val sort = sortOrder
        searchJob = lifecycleScope.launch {
            if (!immediate) {
                delay(350)
            }
            showLoading()
            val outcome = try {
                DirectoryLookupClient.searchStations(
                    query = query,
                    filter = filter,
                    codecFilter = codec,
                    minBitrateKbps = minBitrate,
                    sortOrder = sort,
                    limit = 40
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            when (outcome) {
                is StationSearchOutcome.Success -> {
                    if (outcome.stations.isEmpty()) {
                        showStatus(getString(R.string.phone_directory_empty), showRetry = false)
                    } else {
                        showResults(outcome.stations)
                    }
                }
                StationSearchOutcome.Failure -> {
                    showStatus(getString(R.string.phone_directory_error), showRetry = true)
                }
            }
        }
    }

    private fun showLoading() {
        loadingBar.visibility = View.VISIBLE
        statusContainer.visibility = View.GONE
        stationList.visibility = View.INVISIBLE
    }

    private fun showStatus(message: String, showRetry: Boolean) {
        stopPreview()
        loadingBar.visibility = View.GONE
        stationList.visibility = View.GONE
        statusContainer.visibility = View.VISIBLE
        statusText.text = message
        retryButton.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    private fun showResults(stations: List<DirectoryStation>) {
        if (previewingStreamUrl != null && stations.none { it.streamUrl == previewingStreamUrl }) {
            stopPreview()
        }
        loadingBar.visibility = View.GONE
        statusContainer.visibility = View.GONE
        stationList.visibility = View.VISIBLE
        adapter.submit(stations)
        val scrollTarget = pendingScrollPosition.coerceIn(0, (stations.size - 1).coerceAtLeast(0))
        pendingScrollPosition = 0
        stationList.scrollToPosition(scrollTarget)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun togglePreview(station: DirectoryStation) {
        if (previewingStreamUrl == station.streamUrl) {
            stopPreview()
            return
        }
        stopPreview()
        previewingStreamUrl = station.streamUrl
        adapter.notifyDataSetChanged()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val player = runCatching {
            ExoPlayer.Builder(this)
                .setAudioAttributes(audioAttrs, true)
                .build()
                .apply {
                    addListener(object : Player.Listener {
                        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                            val title = mediaMetadata.title?.toString()?.trim().orEmpty()
                            val artist = mediaMetadata.artist?.toString()?.trim().orEmpty()
                            val nowPlaying = listOf(artist, title)
                                .filter { it.isNotEmpty() }
                                .distinct()
                                .joinToString(" - ")
                            if (nowPlaying.isNotEmpty()) {
                                val existing = icyProbeCache[station.streamUrl]
                                if (existing !is IcyProbeOutcome.Supported || existing.nowPlaying != nowPlaying) {
                                    icyProbeCache[station.streamUrl] = IcyProbeOutcome.Supported(
                                        nowPlaying = nowPlaying,
                                        icyName = null
                                    )
                                    adapter.notifyDataSetChanged()
                                }
                            }
                        }

                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            stopPreview()
                            Toast.makeText(
                                this@PhoneDirectoryActivity,
                                "Preview unavailable",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    })
                    setMediaItem(MediaItem.fromUri(station.streamUrl))
                    prepare()
                    playWhenReady = true
                }
        }.getOrElse {
            stopPreview()
            Toast.makeText(this, "Preview unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        previewPlayer = player
    }

    private fun stopPreview() {
        previewPlayer?.runCatching {
            stop()
            release()
        }
        previewPlayer = null
        if (previewingStreamUrl != null) {
            previewingStreamUrl = null
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun isInActiveTarget(streamUrl: String): Boolean {
        val currentId = targetSourceId
        if (!currentId.isNullOrBlank()) {
            return catalogStore.hasStreamInSource(currentId, streamUrl)
        }
        if (!draftPlaylistName.isNullOrBlank()) {
            return false
        }
        return catalogStore.hasStreamInSource(PlaylistLibrary.DIRECTORY_COLLECTION_ID, streamUrl)
    }

    private fun toggleAddStation(station: DirectoryStation) {
        if (!pendingMutations.add(station.streamUrl)) return
        val inTarget = isInActiveTarget(station.streamUrl)
        val selectedId = targetSourceId
        val selectedDraft = draftPlaylistName
        val selectedLabel = activeTargetName()
        lifecycleScope.launch {
            try {
                if (inTarget) {
                    val removeSourceId = selectedId ?: PlaylistLibrary.DIRECTORY_COLLECTION_ID
                    val removed = catalogStore.removeDirectoryStationFromPlaylistAsync(
                        station.streamUrl,
                        removeSourceId
                    )
                    if (removed && selectedId != null &&
                        catalogStore.playlists().none { it.id == selectedId }
                    ) {
                        targetSourceId = null
                        if (selectedLabel != PlaylistLibrary.DIRECTORY_COLLECTION_NAME) {
                            draftPlaylistName = selectedLabel
                        }
                    }
                } else {
                    runCatching {
                        catalogStore.addDirectoryStationToPlaylistAsync(
                            station = station,
                            targetSourceId = selectedId,
                            newPlaylistName = selectedDraft
                        )
                    }.onSuccess { savedSource ->
                        targetSourceId = savedSource.id
                        draftPlaylistName = null
                    }.onFailure { error ->
                        Toast.makeText(
                            this@PhoneDirectoryActivity,
                            error.message ?: "Could not add station",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } finally {
                pendingMutations.remove(station.streamUrl)
                updateTargetPlaylistBar()
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun showStationInfoDialog(station: DirectoryStation) {
        val theme = AppearanceTheme.current(this)
        val container = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        val icyBox = PhoneUi.column(this).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(PhoneUi.FIELD)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), PhoneUi.CONTROL)
            }
        }
        val icyHeadline = PhoneUi.text(this, "Checking artist & track info…", 13.5f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.MUTED)
        }
        val icySubline = PhoneUi.text(this, "", 12.5f).apply {
            visibility = View.GONE
        }
        icyBox.addView(icyHeadline)
        icyBox.addView(icySubline)
        container.addView(icyBox, LinearLayout.LayoutParams(-1, -2))

        fun renderIcyOutcome(outcome: IcyProbeOutcome) {
            when (outcome) {
                is IcyProbeOutcome.Supported -> {
                    icyBox.background = GradientDrawable().apply {
                        setColor(0xFF182A22.toInt())
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), 0xFF2F5D46.toInt())
                    }
                    icyHeadline.text = "✓ Sends artist & track info"
                    icyHeadline.setTextColor(0xFF7CE0A3.toInt())
                    if (!outcome.nowPlaying.isNullOrBlank()) {
                        icySubline.text = "Now playing: ${outcome.nowPlaying}"
                        icySubline.setTextColor(0xFFD8E2EC.toInt())
                        icySubline.visibility = View.VISIBLE
                    } else {
                        icySubline.text = "ICY metadata header active"
                        icySubline.setTextColor(PhoneUi.MUTED)
                        icySubline.visibility = View.VISIBLE
                    }
                }
                IcyProbeOutcome.NotDetected -> {
                    icyBox.background = GradientDrawable().apply {
                        setColor(PhoneUi.FIELD)
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), PhoneUi.CONTROL)
                    }
                    icyHeadline.text = "No ICY track metadata detected"
                    icyHeadline.setTextColor(PhoneUi.MUTED)
                    icySubline.visibility = View.GONE
                }
                IcyProbeOutcome.Unavailable -> {
                    icyBox.background = GradientDrawable().apply {
                        setColor(PhoneUi.FIELD)
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), PhoneUi.CONTROL)
                    }
                    icyHeadline.text = "Could not check (stream unreachable)"
                    icyHeadline.setTextColor(PhoneUi.MUTED)
                    icySubline.visibility = View.GONE
                }
            }
        }

        fun addDetail(label: String, value: String, selectable: Boolean = false) {
            if (value.isBlank()) return
            container.addView(PhoneUi.gap(this, 12))
            container.addView(
                PhoneUi.text(this, label, 11.5f, muted = true).apply {
                    setTypeface(typeface, Typeface.BOLD)
                }
            )
            container.addView(PhoneUi.gap(this, 2))
            container.addView(
                PhoneUi.text(this, value, 14f).apply {
                    if (selectable) {
                        setTextIsSelectable(true)
                        setTextColor(0xFF9FC5E8.toInt())
                    }
                }
            )
        }

        addDetail("QUALITY", station.qualityLabel.ifBlank { "Unknown" })
        val locationParts = buildList {
            val countryLabel = when {
                station.country.isNotBlank() && station.countryCode.isNotBlank() ->
                    "${station.country} (${station.countryCode})"
                station.country.isNotBlank() -> station.country
                station.countryCode.isNotBlank() -> station.countryCode
                else -> ""
            }
            if (countryLabel.isNotEmpty()) add(countryLabel)
            if (station.state.isNotBlank()) add(station.state)
            if (station.language.isNotBlank()) {
                add(
                    station.language.split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .take(3)
                        .joinToString(", ") { lang ->
                            lang.replaceFirstChar { ch ->
                                if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                            }
                        }
                )
            }
        }
        addDetail("LOCATION & LANGUAGE", locationParts.joinToString(" · "))

        val fullTags = station.tags.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http", ignoreCase = true) }
            .distinctBy { it.lowercase(Locale.US) }
            .joinToString(", ") { tag ->
                tag.split(' ')
                    .filter { it.isNotEmpty() }
                    .joinToString(" ") { w ->
                        w.replaceFirstChar { ch ->
                            if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                        }
                    }
            }
        addDetail("GENRES & TAGS", fullTags)
        if (station.votes > 0) {
            addDetail("POPULARITY", "${station.votes} votes")
        }
        addDetail("STREAM URL", station.streamUrl, selectable = true)
        station.homepageUrl?.let { addDetail("HOMEPAGE", it, selectable = true) }

        val targetName = activeTargetName()
        val added = isInActiveTarget(station.streamUrl)
        val previewing = previewingStreamUrl == station.streamUrl

        val scroll = ScrollView(this).apply { addView(container) }
        var probeJob: Job? = null
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(station.name)
            .setView(scroll)
            .setNeutralButton(if (previewing) "Stop preview" else "Preview") { _, _ ->
                togglePreview(station)
            }
            .setNegativeButton("Close", null)
            .setPositiveButton(if (added) "Remove" else "+ Add to $targetName") { _, _ ->
                toggleAddStation(station)
            }
            .create()
        dialog.setOnDismissListener {
            probeJob?.cancel()
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(theme.accent)

        val cached = icyProbeCache[station.streamUrl]
        if (cached != null) {
            renderIcyOutcome(cached)
        } else {
            probeJob = lifecycleScope.launch {
                val result = DirectoryLookupClient.probeIcyMetadata(station.streamUrl)
                icyProbeCache[station.streamUrl] = result
                renderIcyOutcome(result)
                if (result is IcyProbeOutcome.Supported) {
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun dp(value: Int) = PhoneUi.dp(this, value)

    private inner class DirectoryAdapter : RecyclerView.Adapter<DirectoryAdapter.Holder>() {
        private val items = ArrayList<DirectoryStation>()

        fun submit(stations: List<DirectoryStation>) {
            items.clear()
            items.addAll(stations)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = PhoneUi.row(this@PhoneDirectoryActivity).apply {
                background = PhoneUi.shape(this@PhoneDirectoryActivity, PhoneUi.SURFACE, 14)
                setPadding(dp(12), dp(10), dp(8), dp(10))
                minimumHeight = dp(78)
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(8)
                }
            }

            val addBtn = Button(this@PhoneDirectoryActivity).apply {
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                isAllCaps = false
                includeFontPadding = false
                gravity = Gravity.CENTER
                minHeight = dp(44)
                minimumHeight = dp(44)
                minWidth = dp(44)
                minimumWidth = dp(44)
                setPadding(0, 0, 0, 0)
                backgroundTintList = null
            }
            row.addView(addBtn, LinearLayout.LayoutParams(dp(44), dp(44)))

            val labels = PhoneUi.column(this@PhoneDirectoryActivity).apply {
                setPadding(dp(12), 0, dp(6), 0)
                isClickable = true
                isFocusable = true
            }
            val title = PhoneUi.text(this@PhoneDirectoryActivity, "", 16f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
            }
            val subtitle = PhoneUi.text(this@PhoneDirectoryActivity, "", 13f, muted = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val pillRow = PhoneUi.row(this@PhoneDirectoryActivity)
            val qualityPill = TextView(this@PhoneDirectoryActivity).apply {
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFD8E2EC.toInt())
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = PhoneUi.shape(this@PhoneDirectoryActivity, 0xFF2D343E.toInt(), 8)
            }
            val countryPill = TextView(this@PhoneDirectoryActivity).apply {
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFB8C4D0.toInt())
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(7), dp(3), dp(7), dp(3))
                background = PhoneUi.shape(this@PhoneDirectoryActivity, 0xFF262C35.toInt(), 8)
            }
            val trackInfoPill = TextView(this@PhoneDirectoryActivity).apply {
                text = "♪ Track info"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFF7CE0A3.toInt())
                includeFontPadding = false
                maxLines = 1
                setPadding(dp(7), dp(3), dp(7), dp(3))
                background = PhoneUi.shape(this@PhoneDirectoryActivity, 0xFF1E3328.toInt(), 8)
                visibility = View.GONE
            }
            pillRow.addView(qualityPill, LinearLayout.LayoutParams(-2, -2))
            pillRow.addView(
                countryPill,
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(6)
                }
            )
            pillRow.addView(
                trackInfoPill,
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(6)
                }
            )
            labels.addView(title)
            labels.addView(PhoneUi.gap(this@PhoneDirectoryActivity, 2))
            labels.addView(subtitle)
            labels.addView(PhoneUi.gap(this@PhoneDirectoryActivity, 4))
            labels.addView(pillRow, LinearLayout.LayoutParams(-2, -2))
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))

            val previewBtn = PhoneUi.icon(
                this@PhoneDirectoryActivity,
                R.drawable.ic_transport_play,
                getString(R.string.phone_directory_preview),
                size = 48
            ).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            row.addView(previewBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

            return Holder(
                row,
                addBtn,
                labels,
                title,
                subtitle,
                pillRow,
                qualityPill,
                countryPill,
                trackInfoPill,
                previewBtn
            )
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val station = items[position]
            val theme = AppearanceTheme.current(this@PhoneDirectoryActivity)
            val added = isInActiveTarget(station.streamUrl)
            val previewing = previewingStreamUrl == station.streamUrl
            val hasTrackInfo = icyProbeCache[station.streamUrl] is IcyProbeOutcome.Supported

            holder.title.text = station.name
            val genresText = station.genresLine
            val qualityText = station.qualityLabel
            val countryText = station.countryPillLabel

            if (genresText.isNotBlank()) {
                holder.subtitle.visibility = View.VISIBLE
                holder.subtitle.text = genresText
            } else if (qualityText.isBlank() && countryText.isBlank() && !hasTrackInfo) {
                holder.subtitle.visibility = View.VISIBLE
                holder.subtitle.text = getString(R.string.phone_directory_default_subtitle)
            } else {
                holder.subtitle.visibility = View.GONE
            }

            if (qualityText.isNotBlank()) {
                holder.qualityPill.visibility = View.VISIBLE
                holder.qualityPill.text = qualityText
            } else {
                holder.qualityPill.visibility = View.GONE
            }

            if (countryText.isNotBlank()) {
                holder.countryPill.visibility = View.VISIBLE
                holder.countryPill.text = countryText
                val lp = holder.countryPill.layoutParams as? LinearLayout.LayoutParams
                if (lp != null) {
                    val desiredMargin = if (qualityText.isNotBlank()) dp(6) else 0
                    if (lp.marginStart != desiredMargin) {
                        lp.marginStart = desiredMargin
                        holder.countryPill.layoutParams = lp
                    }
                }
            } else {
                holder.countryPill.visibility = View.GONE
            }

            if (hasTrackInfo) {
                holder.trackInfoPill.visibility = View.VISIBLE
                val lp = holder.trackInfoPill.layoutParams as? LinearLayout.LayoutParams
                if (lp != null) {
                    val desiredMargin = if (qualityText.isNotBlank() || countryText.isNotBlank()) dp(6) else 0
                    if (lp.marginStart != desiredMargin) {
                        lp.marginStart = desiredMargin
                        holder.trackInfoPill.layoutParams = lp
                    }
                }
            } else {
                holder.trackInfoPill.visibility = View.GONE
            }

            holder.pillRow.visibility =
                if (qualityText.isNotBlank() || countryText.isNotBlank() || hasTrackInfo) {
                    View.VISIBLE
                } else {
                    View.GONE
                }

            holder.labels.setOnClickListener { showStationInfoDialog(station) }

            holder.previewBtn.setImageResource(
                if (previewing) R.drawable.ic_transport_pause else R.drawable.ic_transport_play
            )
            holder.previewBtn.imageTintList = ColorStateList.valueOf(
                if (previewing) theme.accent else PhoneUi.TEXT
            )
            holder.previewBtn.contentDescription = if (previewing) {
                getString(R.string.phone_directory_stop_preview_desc, station.name)
            } else {
                getString(R.string.phone_directory_preview_desc, station.name)
            }
            holder.previewBtn.setOnClickListener { togglePreview(station) }

            if (added) {
                holder.addBtn.text = "✓"
                holder.addBtn.contentDescription = "Remove ${station.name}"
                holder.addBtn.setTextColor(theme.accent)
                holder.addBtn.background = GradientDrawable().apply {
                    setColor(PhoneUi.FIELD)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), theme.accent)
                }
            } else {
                holder.addBtn.text = "+"
                holder.addBtn.contentDescription = "Add ${station.name}"
                holder.addBtn.setTextColor(PhoneUi.TEXT)
                holder.addBtn.background = PhoneUi.shape(
                    this@PhoneDirectoryActivity,
                    PhoneUi.CONTROL,
                    12
                )
            }
            holder.addBtn.setOnClickListener { toggleAddStation(station) }
        }

        inner class Holder(
            view: View,
            val addBtn: Button,
            val labels: LinearLayout,
            val title: TextView,
            val subtitle: TextView,
            val pillRow: LinearLayout,
            val qualityPill: TextView,
            val countryPill: TextView,
            val trackInfoPill: TextView,
            val previewBtn: ImageButton
        ) : RecyclerView.ViewHolder(view)
    }

    companion object {
        const val EXTRA_TARGET_SOURCE_ID = "target_source_id"

        private const val STATE_ACTIVE_FILTER = "active_filter"
        private const val STATE_CODEC_FILTER = "codec_filter"
        private const val STATE_SORT_ORDER = "sort_order"
        private const val STATE_MIN_BITRATE = "min_bitrate"
        private const val STATE_TARGET_SOURCE_ID = "target_source_id"
        private const val STATE_DRAFT_PLAYLIST_NAME = "draft_playlist_name"
        private const val STATE_SEARCH_QUERY = "search_query"
        private const val STATE_SCROLL_POSITION = "scroll_position"

        private val BADGE_PALETTE = intArrayOf(
            0xFF3E667A.toInt(),
            0xFF8A5830.toInt(),
            0xFF4F6F6E.toInt(),
            0xFF3E694C.toInt(),
            0xFF6B5374.toInt(),
            0xFF7A4B56.toInt()
        )

        internal fun monogram(name: String): String {
            val words = name.trim()
                .split(Regex("\\s+"))
                .map { word -> word.filter(Char::isLetterOrDigit) }
                .filter { it.isNotEmpty() }
            if (words.isEmpty()) return "SR"
            if (words.size == 1) {
                return words[0].take(2).uppercase(Locale.US)
            }
            return "${words[0].first()}${words[1].first()}".uppercase(Locale.US)
        }

        internal fun badgeColor(name: String): Int {
            val index = (name.hashCode() and 0x7fffffff) % BADGE_PALETTE.size
            return BADGE_PALETTE[index]
        }
    }
}
