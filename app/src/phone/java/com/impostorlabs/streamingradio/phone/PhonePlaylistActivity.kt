package com.impostorlabs.streamingradio.phone

import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.impostorlabs.streamingradio.data.PlaylistSource
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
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
    private lateinit var playlistRemoveButton: Button
    private lateinit var playlistRows: RecyclerView
    private lateinit var playlistAdapter: PhoneStationAdapter
    private val playlistFollow = PhoneStationFollow()
    private val playlistRefreshModel by lazy {
        ViewModelProvider(this)[RefreshModel::class.java]
    }
    private val playlistSourceId get() = intent.getStringExtra("source_id").orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        observePlaylistRefresh()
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
        playlistHeader.addView(
            PhoneUi.button(this@PhonePlaylistActivity, "Done", true) { finish() }
        )
        addView(playlistHeader)

        playlistLocation = PhoneUi.text(this@PhonePlaylistActivity, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        playlistCount = PhoneUi.text(this@PhonePlaylistActivity, muted = true)
        playlistStatus = PhoneUi.text(this@PhonePlaylistActivity, size = 14f).apply {
            setTextColor(PhoneUi.WARNING)
        }
        addView(playlistLocation)
        addView(playlistCount)
        addView(playlistStatus)

        val playlistActions = PhoneUi.row(this@PhonePlaylistActivity)
        playlistRefreshButton = PhoneUi.button(this@PhonePlaylistActivity, "Refresh playlist") {
            currentPlaylist()?.let { source -> playlistRefreshModel.refresh(repo, source) }
        }
        playlistRemoveButton = PhoneUi.button(this@PhonePlaylistActivity, "Remove playlist") {
            currentPlaylist()?.let(::confirmPlaylistRemoval)
        }.apply {
            tag = "phone_playlist_detail_remove"
            setTextColor(PhoneUi.WARNING)
        }
        playlistActions.addView(
            playlistRefreshButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = PhoneUi.dp(context, 8)
            }
        )
        playlistActions.addView(
            playlistRemoveButton,
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        addView(playlistActions)

        playlistRows = RecyclerView(this@PhonePlaylistActivity).apply {
            layoutManager = LinearLayoutManager(context)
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

        val selectedPlaylist = currentPlaylist()
        playlistHeading.text = selectedPlaylist?.name ?: "Playlist unavailable"
        playlistLocation.text = when {
            selectedPlaylist?.isDirectory == true -> "Added from radio-browser.info"
            selectedPlaylist?.isLocal == true -> "Local playlist"
            else -> selectedPlaylist?.url.orEmpty()
        }
        playlistLocation.contentDescription = playlistLocation.text

        val playlistStations = if (selectedPlaylist == null) {
            emptyList()
        } else {
            repo.sourceStations(playlistSourceId)
        }
        playlistCount.text = "${playlistStations.size} saved stations"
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
                playingStationId
            )
        }

        val refreshState = playlistRefreshModel.state.value
        playlistStatus.text = when {
            selectedPlaylist == null -> "This playlist is no longer available."
            refreshState.failed -> "Could not refresh playlist. Keeping the last saved stations."
            refreshState.busy -> "Refreshing playlist…"
            else -> ""
        }
        if (selectedPlaylist != null && selectedPlaylist.isLocal) {
            playlistRefreshButton.visibility = View.VISIBLE
            playlistRefreshButton.isEnabled = true
            playlistRefreshButton.text = "+ Add stations"
            playlistRefreshButton.setOnClickListener {
                startActivity(
                    Intent(this, PhoneDirectoryActivity::class.java)
                        .putExtra(PhoneDirectoryActivity.EXTRA_TARGET_SOURCE_ID, selectedPlaylist.id)
                )
            }
        } else {
            playlistRefreshButton.visibility =
                if (selectedPlaylist != null && !selectedPlaylist.isLocal) View.VISIBLE else View.GONE
            playlistRefreshButton.isEnabled = !refreshState.busy
            playlistRefreshButton.text = if (refreshState.failed) "Retry refresh" else "Refresh playlist"
            playlistRefreshButton.setOnClickListener {
                currentPlaylist()?.let { source -> playlistRefreshModel.refresh(repo, source) }
            }
        }
        playlistRemoveButton.visibility = if (selectedPlaylist != null) View.VISIBLE else View.GONE
        playlistRemoveButton.isEnabled = !refreshState.busy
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
        MaterialAlertDialogBuilder(this)
            .setTitle("Remove playlist?")
            .setMessage("Remove \"${source.name}\"? Stations only in this playlist will be removed from your library.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Remove") { _, _ ->
                repo.removePlaylist(source.id)
                finish()
            }
            .show()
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
}
