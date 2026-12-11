package com.impostorlabs.streamingradio.phone

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.PlaylistSource
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Browses saved playlist order; selecting a row chooses its playback collection. */
@UnstableApi
class PhonePlaylistActivity : PhonePlaybackActivity() {
    private lateinit var playlistHeading: TextView
    private lateinit var playlistLocation: TextView
    private lateinit var playlistCount: TextView
    private lateinit var playlistStatus: TextView
    private lateinit var playlistRefreshButton: Button
    private lateinit var playlistReorderButton: Button
    private lateinit var playlistRemoveButton: Button
    private lateinit var playlistExportButton: Button
    private lateinit var playlistRows: RecyclerView
    private lateinit var playlistAdapter: PhoneStationAdapter
    private lateinit var reorderAdapter: ReorderAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private var editingOrder: Boolean = false
    private var pendingExportContent: String? = null
    private var pendingExportName: String = "playlist.m3u"
    private val exportPlaylistLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri: Uri? ->
        val body = pendingExportContent
        val name = pendingExportName
        pendingExportContent = null
        if (uri == null || body == null) return@registerForActivityResult
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            } ?: error("Could not open destination file")
        }.onSuccess {
            Toast.makeText(this, "Exported $name", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, err.message ?: "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    private val playlistFollow = PhoneStationFollow()
    private val playlistRefreshModel by lazy {
        ViewModelProvider(this)[RefreshModel::class.java]
    }
    private val playlistSourceId get() = intent.getStringExtra("source_id").orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        editingOrder = savedInstanceState?.getBoolean(STATE_EDITING_ORDER, false) ?: false
        super.onCreate(savedInstanceState)
        observePlaylistRefresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EDITING_ORDER, editingOrder)
    }

    override fun onStop() {
        playlistFollow.reset()
        super.onStop()
    }

    override fun stationAreaReady() = !playlistFollow.isCentering

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptPlaylistRequest(intent)
    }

    private fun observePlaylistRefresh() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                playlistRefreshModel.state.collect { renderContent() }
            }
        }
    }

    private fun acceptPlaylistRequest(intent: Intent) {
        setIntent(intent)
        editingOrder = false
        renderContent()
    }

    private fun consumePlaylistCenterRequest(): Boolean {
        val request = intent
        if (!request.getBooleanExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION, false)) {
            return false
        }
        request.removeExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION)
        return true
    }

    override fun buildBody(): View = PhoneUi.column(this).apply {
        val playlistHeader = PhoneUi.row(this@PhonePlaylistActivity)
        playlistHeading = PhoneUi.heading(this@PhonePlaylistActivity, "Playlist")
        playlistHeader.addView(playlistHeading, LinearLayout.LayoutParams(0, -2, 1f))
        playlistExportButton = PhoneUi.button(this@PhonePlaylistActivity, "Export") {
            exportCurrentPlaylist()
        }.apply {
            tag = "phone_playlist_detail_export"
        }
        playlistHeader.addView(
            playlistExportButton,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = PhoneUi.dp(context, 8)
            }
        )
        playlistHeader.addView(
            PhoneUi.button(this@PhonePlaylistActivity, "Done", true) { finish() }
        )
        addView(playlistHeader)

        playlistLocation = PhoneUi.text(this@PhonePlaylistActivity, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        playlistCount = PhoneUi.text(this@PhonePlaylistActivity, muted = true)
        playlistStatus = PhoneUi.text(this@PhonePlaylistActivity, size = 14f, muted = true).apply {
            androidx.core.view.ViewCompat.setAccessibilityLiveRegion(
                this,
                androidx.core.view.ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
            )
        }
        addView(playlistLocation)
        addView(playlistCount)
        addView(playlistStatus)

        val playlistActions = PhoneUi.row(this@PhonePlaylistActivity)
        playlistRefreshButton = PhoneUi.button(this@PhonePlaylistActivity, "Refresh playlist") {
            currentPlaylist()?.let { source -> playlistRefreshModel.refresh(repo, source) }
        }
        playlistReorderButton = PhoneUi.button(this@PhonePlaylistActivity, "Manage") {
            editingOrder = !editingOrder
            renderContent()
        }.apply {
            tag = "phone_playlist_detail_reorder"
        }
        playlistRemoveButton = PhoneUi.button(this@PhonePlaylistActivity, "Remove") {
            currentPlaylist()?.let(::confirmPlaylistRemoval)
        }.apply {
            tag = "phone_playlist_detail_remove"
            setTextColor(PhoneUi.WARNING)
        }
        playlistActions.addView(
            playlistRefreshButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = PhoneUi.dp(context, 6)
            }
        )
        playlistActions.addView(
            playlistReorderButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = PhoneUi.dp(context, 6)
            }
        )
        playlistActions.addView(
            playlistRemoveButton,
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        addView(playlistActions)

        playlistRows = RecyclerView(this@PhonePlaylistActivity).apply {
            layoutManager = LinearLayoutManager(context)
            clipToPadding = false
            setPadding(0, 0, 0, playbackStatusHeight() + dp(8))
        }
        playlistAdapter = PhoneStationAdapter(
            this@PhonePlaylistActivity,
            prefs,
            repo,
            showStreamUrl = true
        ) { station ->
            playStation(
                station,
                "/playlist/$playlistSourceId",
                explicitCollectionSelection = true
            )
        }
        reorderAdapter = ReorderAdapter()
        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            private var movedDuringDrag = false

            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                reorderAdapter.moveItem(from, to)
                movedDuringDrag = true
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                val theme = AppearanceTheme.current(this@PhonePlaylistActivity)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    viewHolder.itemView.background = GradientDrawable().apply {
                        setColor(0xFF28313D.toInt())
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(2), theme.accent)
                    }
                } else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE && movedDuringDrag) {
                    movedDuringDrag = false
                    persistReorder()
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.background =
                    PhoneUi.shape(this@PhonePlaylistActivity, PhoneUi.SURFACE, 12)
            }
        })
        itemTouchHelper.attachToRecyclerView(playlistRows)

        playlistRows.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0 || recyclerView.adapter !== playlistAdapter) return
                val playlistLayout = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val leadingRow = playlistLayout.findFirstVisibleItemPosition()
                val trailingRow = playlistLayout.findLastVisibleItemPosition()
                if (dy > 0) {
                    playlistAdapter.prefetchAhead(trailingRow + 1, trailingRow + 32)
                } else {
                    playlistAdapter.prefetchAhead(
                        leadingRow - 32,
                        leadingRow - 1,
                        backwards = true
                    )
                }
            }
        })
        playlistRows.adapter = playlistAdapter
        addView(playlistRows, LinearLayout.LayoutParams(-1, 0, 1f))
        animateStationArea(playlistRows)
    }

    override fun renderContent() {
        val playbackSnapshot = LivePlaybackHub.snapshot()
        if (!::playlistRows.isInitialized) return

        val theme = AppearanceTheme.current(this)
        val selectedPlaylist = currentPlaylist()
        val isLocal = selectedPlaylist?.isLocal == true
        if (selectedPlaylist == null) {
            editingOrder = false
        }

        playlistHeading.text = selectedPlaylist?.name ?: "Playlist unavailable"
        playlistLocation.text = when {
            selectedPlaylist?.isDirectory == true -> "Added from radio-browser.info"
            isLocal -> "Local playlist"
            else -> selectedPlaylist?.url.orEmpty()
        }
        playlistLocation.contentDescription = playlistLocation.text

        val playlistStations = if (selectedPlaylist == null) {
            emptyList()
        } else {
            repo.sourceStations(playlistSourceId)
        }
        playlistCount.text = if (playlistStations.size == 1) {
            "1 saved station"
        } else {
            "${playlistStations.size} saved stations"
        }

        if (editingOrder && selectedPlaylist != null) {
            if (playlistRows.adapter !== reorderAdapter) {
                playlistRows.adapter = reorderAdapter
            }
            reorderAdapter.submit(playlistStations, isLocal)
        } else {
            if (playlistRows.adapter !== playlistAdapter) {
                playlistRows.adapter = playlistAdapter
            }
            playlistAdapter.update(playlistStations)
            prefetchPlaylistRows()

            val castSnapshot = PhoneCastRouting.get(applicationContext).displaySnapshot()
            val playingStationId = if (castSnapshot == null) {
                playbackSnapshot.activeChannelId
            } else {
                castSnapshot.stationId
            }
            if (consumePlaylistCenterRequest()) {
                playlistFollow.centerBeforeDraw(
                    playlistRows,
                    playlistAdapter,
                    playlistSourceId,
                    playingStationId
                )
            } else {
                playlistFollow.reveal(
                    playlistRows,
                    playlistAdapter,
                    playlistSourceId,
                    playingStationId,
                    scrollOnInitialSelection = false
                )
            }
        }

        val refreshState = playlistRefreshModel.state.value
        playlistStatus.text = when {
            selectedPlaylist == null -> "This playlist is no longer available."
            refreshState.failed -> "Could not refresh playlist. Keeping the last saved stations."
            refreshState.busy -> "Refreshing playlist…"
            editingOrder && isLocal -> "Drag ≡, tap ▲/▼ to reorder, or ⇄ to move to another playlist"
            editingOrder -> "Tap ⇄ to copy any station into one of your playlists"
            else -> ""
        }
        val isStatusError = selectedPlaylist == null || refreshState.failed
        playlistStatus.setTextColor(
            when {
                isStatusError -> PhoneUi.WARNING
                editingOrder -> theme.accent
                else -> PhoneUi.MUTED
            }
        )

        if (selectedPlaylist != null && isLocal) {
            playlistRefreshButton.visibility = View.VISIBLE
            playlistRefreshButton.isEnabled = true
            playlistRefreshButton.text = "+ Add"
            playlistRefreshButton.setOnClickListener {
                startActivity(
                    Intent(this, PhoneDirectoryActivity::class.java)
                        .putExtra(PhoneDirectoryActivity.EXTRA_TARGET_SOURCE_ID, selectedPlaylist.id)
                )
            }
        } else {
            playlistRefreshButton.visibility =
                if (selectedPlaylist != null && !isLocal) View.VISIBLE else View.GONE
            playlistRefreshButton.isEnabled = !refreshState.busy
            playlistRefreshButton.text = if (refreshState.failed) "Retry" else "Refresh"
            playlistRefreshButton.setOnClickListener {
                currentPlaylist()?.let { source -> playlistRefreshModel.refresh(repo, source) }
            }
        }

        playlistReorderButton.visibility = if (selectedPlaylist != null && playlistStations.isNotEmpty()) {
            View.VISIBLE
        } else {
            View.GONE
        }
        playlistReorderButton.text = if (editingOrder) "Done editing" else "Manage"
        playlistReorderButton.setTextColor(if (editingOrder) theme.onAccent else PhoneUi.TEXT)
        playlistReorderButton.background = PhoneUi.rippleSurface(
            this,
            if (editingOrder) theme.accent else PhoneUi.CONTROL,
            radius = 12,
            darkRipple = editingOrder
        )

        playlistRemoveButton.visibility = if (selectedPlaylist != null) View.VISIBLE else View.GONE
        playlistRemoveButton.isEnabled = !refreshState.busy
        playlistExportButton.visibility =
            if (selectedPlaylist != null && playlistStations.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun exportCurrentPlaylist() {
        val source = currentPlaylist() ?: return
        val stations = repo.sourceStations(source.id)
        if (stations.isEmpty()) {
            Toast.makeText(this, "No stations to export", Toast.LENGTH_SHORT).show()
            return
        }
        val safeBase = source.name
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim()
            .ifEmpty { "playlist" }
        val fileName = if (safeBase.endsWith(".m3u", ignoreCase = true)) safeBase else "$safeBase.m3u"
        pendingExportContent = PlaylistM3uCodec.format(stations)
        pendingExportName = fileName
        exportPlaylistLauncher.launch(fileName)
    }

    private fun persistReorder() {
        val uris = reorderAdapter.streamUris()
        lifecycleScope.launch {
            repo.reorderLocalPlaylistAsync(playlistSourceId, uris)
            renderContent()
        }
    }

    private fun nudgeStation(from: Int, delta: Int) {
        val to = from + delta
        if (to !in 0 until reorderAdapter.itemCount) return
        reorderAdapter.moveItem(from, to)
        persistReorder()
    }

    private fun removeSingleStation(station: RadioStation) {
        lifecycleScope.launch {
            repo.removeDirectoryStationFromPlaylistAsync(station.streamUri, playlistSourceId)
            if (currentPlaylist() == null) {
                finish()
            } else {
                renderContent()
            }
        }
    }

    private fun showMoveStationDialog(station: RadioStation) {
        val source = currentPlaylist() ?: return
        val canMove = source.isLocal
        val theme = AppearanceTheme.current(this)
        val otherLocals = repo.playlists().filter { it.isLocal && it.id != source.id }
        val hasDirectory = repo.playlists().any { it.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL }
        var copyOnly = !canMove

        val container = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        var dialog: AlertDialog? = null

        if (canMove) {
            val modeRow = PhoneUi.row(this)
            val moveTab = Button(this).apply {
                text = "Move"
                textSize = 13.5f
                isAllCaps = false
                includeFontPadding = false
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                backgroundTintList = null
            }
            val copyTab = Button(this).apply {
                text = "Copy"
                textSize = 13.5f
                isAllCaps = false
                includeFontPadding = false
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                backgroundTintList = null
            }
            fun styleModeTabs() {
                moveTab.setTextColor(if (!copyOnly) theme.onAccent else PhoneUi.TEXT)
                moveTab.background = PhoneUi.shape(this, if (!copyOnly) theme.accent else PhoneUi.CONTROL, 18)
                copyTab.setTextColor(if (copyOnly) theme.onAccent else PhoneUi.TEXT)
                copyTab.background = PhoneUi.shape(this, if (copyOnly) theme.accent else PhoneUi.CONTROL, 18)
            }
            moveTab.setOnClickListener { copyOnly = false; styleModeTabs() }
            copyTab.setOnClickListener { copyOnly = true; styleModeTabs() }
            styleModeTabs()
            modeRow.addView(moveTab, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            modeRow.addView(copyTab, LinearLayout.LayoutParams(0, -2, 1f))
            container.addView(modeRow)
            container.addView(PhoneUi.gap(this, 12))
        }

        fun executeTransfer(targetId: String?, newName: String?) {
            dialog?.dismiss()
            lifecycleScope.launch {
                runCatching {
                    repo.moveStationToLocalPlaylistAsync(
                        station = station,
                        fromSourceId = source.id,
                        targetSourceId = targetId,
                        newPlaylistName = newName,
                        copyOnly = copyOnly
                    )
                }.onSuccess { target ->
                    val verb = if (copyOnly) "Copied" else "Moved"
                    Toast.makeText(
                        this@PhonePlaylistActivity,
                        "$verb to ${target.name}",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (currentPlaylist() == null) {
                        finish()
                    } else {
                        renderContent()
                    }
                }.onFailure { err ->
                    Toast.makeText(
                        this@PhonePlaylistActivity,
                        err.message ?: "Could not update playlist",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        fun addTargetRow(label: String, count: Int, onClick: () -> Unit) {
            val row = PhoneUi.row(this).apply {
                minimumHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = PhoneUi.shape(this@PhonePlaylistActivity, PhoneUi.FIELD, 10)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            row.addView(
                PhoneUi.text(this, "$label ($count)", 15f).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            row.addView(PhoneUi.text(this, "→", 16f).apply {
                setTextColor(theme.accent)
                layoutParams = LinearLayout.LayoutParams(-2, -2)
            })
            container.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        if (!hasDirectory && source.url != PlaylistLibrary.DIRECTORY_COLLECTION_URL) {
            addTargetRow(PlaylistLibrary.DIRECTORY_COLLECTION_NAME, 0) {
                executeTransfer(targetId = null, newName = null)
            }
        }
        for (target in otherLocals) {
            addTargetRow(target.name, repo.sourceStations(target.id).size) {
                executeTransfer(targetId = target.id, newName = null)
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

        val newRow = PhoneUi.row(this)
        val nameInput = EditText(this).apply {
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
        val goBtn = Button(this).apply {
            text = if (canMove) "Go" else "Copy"
            textSize = 14f
            isAllCaps = false
            includeFontPadding = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(theme.onAccent)
            backgroundTintList = null
            background = PhoneUi.shape(this@PhonePlaylistActivity, theme.accent, 10)
            setOnClickListener {
                val entered = nameInput.text?.toString()?.trim().orEmpty()
                if (entered.isEmpty()) {
                    Toast.makeText(this@PhonePlaylistActivity, "Enter a playlist name", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                executeTransfer(targetId = null, newName = entered.take(60))
            }
        }
        newRow.addView(nameInput, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        newRow.addView(goBtn, LinearLayout.LayoutParams(-2, -2))
        container.addView(newRow, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply { addView(container) }
        dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(if (canMove) "Move \"${station.title}\"" else "Copy \"${station.title}\"")
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
    }

    private fun currentPlaylist(): PlaylistSource? =
        repo.playlists().firstOrNull { it.id == playlistSourceId }

    private fun prefetchPlaylistRows() {
        val playlistLayout = playlistRows.layoutManager as? LinearLayoutManager
        val leadingRow = playlistLayout?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        if (leadingRow == RecyclerView.NO_POSITION) {
            playlistAdapter.prefetchAhead(0, 31)
            return
        }
        val trailingRow = playlistLayout?.findLastVisibleItemPosition() ?: leadingRow
        playlistAdapter.prefetchAhead(leadingRow, trailingRow + 31)
    }

    private fun confirmPlaylistRemoval(source: PlaylistSource) {
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle("Remove playlist?")
            .setMessage("Remove \"${source.name}\"? Stations only in this playlist will be removed from your library.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Remove") { _, _ ->
                repo.removePlaylist(source.id)
                finish()
            }
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(PhoneUi.WARNING)
    }

    private inner class ReorderAdapter : RecyclerView.Adapter<ReorderAdapter.Holder>() {
        private val items = ArrayList<RadioStation>()
        private var localEditable = false

        fun submit(stations: List<RadioStation>, isLocal: Boolean) {
            items.clear()
            items.addAll(stations)
            localEditable = isLocal
            notifyDataSetChanged()
        }

        fun moveItem(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices) return
            Collections.swap(items, from, to)
            notifyItemMoved(from, to)
        }

        fun streamUris(): List<String> = items.map { it.streamUri }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = PhoneUi.row(this@PhonePlaylistActivity).apply {
                background = PhoneUi.shape(this@PhonePlaylistActivity, PhoneUi.SURFACE, 12)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                minimumHeight = dp(64)
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(8)
                }
            }

            val dragHandle = TextView(this@PhonePlaylistActivity).apply {
                text = "≡"
                textSize = 22f
                gravity = Gravity.CENTER
                setTextColor(PhoneUi.MUTED)
                includeFontPadding = false
                contentDescription = "Drag to reorder"
            }
            row.addView(dragHandle, LinearLayout.LayoutParams(dp(38), dp(44)))

            val labels = PhoneUi.column(this@PhonePlaylistActivity).apply {
                setPadding(dp(4), 0, dp(6), 0)
                isClickable = true
                isFocusable = true
            }
            val title = PhoneUi.text(this@PhonePlaylistActivity, "", 15f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
            }
            val genre = PhoneUi.text(this@PhonePlaylistActivity, "", 12f, muted = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            labels.addView(title)
            labels.addView(genre)
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))

            fun miniAction(label: String, textColor: Int, bgColor: Int): Button =
                Button(this@PhonePlaylistActivity).apply {
                    text = label
                    textSize = 13f
                    isAllCaps = false
                    includeFontPadding = false
                    minWidth = dp(36)
                    minimumWidth = dp(36)
                    minHeight = dp(36)
                    minimumHeight = dp(36)
                    setPadding(0, 0, 0, 0)
                    setTextColor(textColor)
                    backgroundTintList = null
                    background = PhoneUi.shape(this@PhonePlaylistActivity, bgColor, 8)
                }

            val moveBtn = miniAction("⇄", PhoneUi.TEXT, PhoneUi.CONTROL)
            val upBtn = miniAction("▲", PhoneUi.TEXT, PhoneUi.CONTROL)
            val downBtn = miniAction("▼", PhoneUi.TEXT, PhoneUi.CONTROL)
            val removeBtn = miniAction("✕", PhoneUi.WARNING, 0xFF3A262A.toInt())

            row.addView(moveBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
            row.addView(upBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
            row.addView(downBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
            row.addView(removeBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })

            return Holder(row, dragHandle, labels, title, genre, moveBtn, upBtn, downBtn, removeBtn)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val station = items[position]
            holder.title.text = station.title
            holder.genre.text = station.category.ifBlank { "Station" }
            holder.labels.setOnClickListener { showMoveStationDialog(station) }

            holder.moveBtn.contentDescription = "Move ${station.title} to another playlist"
            holder.moveBtn.setOnClickListener { showMoveStationDialog(station) }

            if (localEditable) {
                holder.dragHandle.visibility = View.VISIBLE
                holder.upBtn.visibility = View.VISIBLE
                holder.downBtn.visibility = View.VISIBLE
                holder.removeBtn.visibility = View.VISIBLE

                holder.dragHandle.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        itemTouchHelper.startDrag(holder)
                    }
                    false
                }

                val canUp = position > 0
                val canDown = position < items.lastIndex
                holder.upBtn.isEnabled = canUp
                holder.upBtn.alpha = if (canUp) 1f else 0.35f
                holder.upBtn.setOnClickListener {
                    val idx = holder.bindingAdapterPosition
                    if (idx > 0) nudgeStation(idx, -1)
                }

                holder.downBtn.isEnabled = canDown
                holder.downBtn.alpha = if (canDown) 1f else 0.35f
                holder.downBtn.setOnClickListener {
                    val idx = holder.bindingAdapterPosition
                    if (idx in 0 until items.lastIndex) nudgeStation(idx, 1)
                }

                holder.removeBtn.contentDescription = "Remove ${station.title} from playlist"
                holder.removeBtn.setOnClickListener { removeSingleStation(station) }
            } else {
                holder.dragHandle.visibility = View.GONE
                holder.upBtn.visibility = View.GONE
                holder.downBtn.visibility = View.GONE
                holder.removeBtn.visibility = View.GONE
            }
        }

        inner class Holder(
            view: View,
            val dragHandle: TextView,
            val labels: LinearLayout,
            val title: TextView,
            val genre: TextView,
            val moveBtn: Button,
            val upBtn: Button,
            val downBtn: Button,
            val removeBtn: Button
        ) : RecyclerView.ViewHolder(view)
    }

    class RefreshModel : ViewModel() {
        data class State(val busy: Boolean = false, val failed: Boolean = false)

        val state = MutableStateFlow(State())

        fun refresh(repo: StationCatalog, source: PlaylistSource) {
            if (state.value.busy || source.isLocal) return
            state.value = State(busy = true)
            viewModelScope.launch {
                try {
                    repo.savePlaylist(source.name, source.url, source.id)
                    state.value = State()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    state.value = State(failed = true)
                }
            }
        }
    }

    companion object {
        private const val STATE_EDITING_ORDER = "editing_order"
    }
}
