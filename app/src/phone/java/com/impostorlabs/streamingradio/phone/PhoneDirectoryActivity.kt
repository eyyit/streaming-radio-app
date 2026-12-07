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
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryFilter
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.DirectoryStation
import com.impostorlabs.streamingradio.data.DirectoryLookupClient.StationSearchOutcome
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

    private lateinit var searchInput: EditText
    private lateinit var chipRow: LinearLayout
    private lateinit var loadingBar: ProgressBar
    private lateinit var statusContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var retryButton: Button
    private lateinit var stationList: RecyclerView
    private lateinit var adapter: DirectoryAdapter

    private var activeFilter: DirectoryFilter = DirectoryFilter.POPULAR
    private var searchJob: Job? = null
    private var previewPlayer: ExoPlayer? = null
    private var previewingStreamUrl: String? = null
    private val pendingMutations = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = PhoneUi.CANVAS

        savedInstanceState?.getString(STATE_ACTIVE_FILTER)?.let { savedId ->
            DirectoryFilter.values().firstOrNull { it.id == savedId }?.let {
                activeFilter = it
            }
        }
        buildScreen()
        if (savedInstanceState == null) {
            runSearch(immediate = true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ACTIVE_FILTER, activeFilter.id)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        runSearch(immediate = true)
    }

    override fun onResume() {
        super.onResume()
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
        content.addView(PhoneUi.gap(this, 12))

        searchInput = EditText(this).apply {
            tag = "phone_directory_search"
            hint = getString(R.string.phone_directory_search_hint)
            setTextColor(PhoneUi.TEXT)
            setHintTextColor(PhoneUi.MUTED)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(PhoneUi.FIELD)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xFF778390.toInt())
            }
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
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    runSearch(immediate = false)
                }
            })
        }
        content.addView(searchInput, LinearLayout.LayoutParams(-1, -2))
        content.addView(PhoneUi.gap(this, 10))

        chipRow = PhoneUi.row(this)
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        renderFilterChips()
        content.addView(chipScroll, LinearLayout.LayoutParams(-1, -2))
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

        root.addView(content, LinearLayout.LayoutParams(-1, -1))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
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
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setTextColor(if (selected) theme.onAccent else PhoneUi.TEXT)
                backgroundTintList = null
                background = PhoneUi.shape(
                    this@PhoneDirectoryActivity,
                    if (selected) theme.accent else PhoneUi.SURFACE,
                    24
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
        searchJob = lifecycleScope.launch {
            if (!immediate) {
                delay(350)
            }
            showLoading()
            val outcome = try {
                DirectoryLookupClient.searchStations(
                    query = query,
                    filter = filter,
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
        stationList.scrollToPosition(0)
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

    private fun toggleAddStation(station: DirectoryStation) {
        if (!pendingMutations.add(station.streamUrl)) return
        val alreadyAdded = catalogStore.hasStream(station.streamUrl)
        lifecycleScope.launch {
            try {
                if (alreadyAdded) {
                    val removed = catalogStore.removeDirectoryStationAsync(station.streamUrl)
                    if (!removed && catalogStore.hasStream(station.streamUrl)) {
                        Toast.makeText(
                            this@PhoneDirectoryActivity,
                            "In an imported playlist — manage in Playlists",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    runCatching {
                        catalogStore.addDirectoryStationAsync(station)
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
                adapter.notifyDataSetChanged()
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
                setPadding(dp(12), dp(10), dp(10), dp(10))
                minimumHeight = dp(68)
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(8)
                }
            }

            val badge = TextView(this@PhoneDirectoryActivity).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(PhoneUi.TEXT)
                includeFontPadding = false
            }
            row.addView(badge, LinearLayout.LayoutParams(dp(44), dp(44)))

            val labels = PhoneUi.column(this@PhoneDirectoryActivity).apply {
                setPadding(dp(12), 0, dp(8), 0)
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
            labels.addView(title)
            labels.addView(PhoneUi.gap(this@PhoneDirectoryActivity, 2))
            labels.addView(subtitle)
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

            val addBtn = Button(this@PhoneDirectoryActivity).apply {
                textSize = 13f
                isAllCaps = false
                includeFontPadding = false
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(76)
                minimumWidth = dp(76)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                backgroundTintList = null
            }
            row.addView(
                addBtn,
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(4)
                }
            )

            return Holder(row, badge, title, subtitle, previewBtn, addBtn)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val station = items[position]
            val theme = AppearanceTheme.current(this@PhoneDirectoryActivity)
            val added = catalogStore.hasStream(station.streamUrl)
            val previewing = previewingStreamUrl == station.streamUrl

            holder.badge.text = monogram(station.name)
            holder.badge.background = PhoneUi.shape(
                this@PhoneDirectoryActivity,
                badgeColor(station.name),
                10
            )
            holder.title.text = station.name
            holder.subtitle.text = station.subtitle.ifBlank {
                getString(R.string.phone_directory_default_subtitle)
            }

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
                holder.addBtn.text = getString(R.string.phone_directory_added)
                holder.addBtn.setTextColor(theme.accent)
                holder.addBtn.background = GradientDrawable().apply {
                    setColor(PhoneUi.FIELD)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), theme.accent)
                }
            } else {
                holder.addBtn.text = getString(R.string.phone_directory_add)
                holder.addBtn.setTextColor(PhoneUi.TEXT)
                holder.addBtn.background = PhoneUi.shape(
                    this@PhoneDirectoryActivity,
                    PhoneUi.CONTROL,
                    18
                )
            }
            holder.addBtn.setOnClickListener { toggleAddStation(station) }
        }

        inner class Holder(
            view: View,
            val badge: TextView,
            val title: TextView,
            val subtitle: TextView,
            val previewBtn: ImageButton,
            val addBtn: Button
        ) : RecyclerView.ViewHolder(view)
    }

    companion object {
        private const val STATE_ACTIVE_FILTER = "active_filter"

        private val BADGE_PALETTE = intArrayOf(
            0xFF3E667A.toInt(),
            0xFF9E683B.toInt(),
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
