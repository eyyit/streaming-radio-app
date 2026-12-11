package com.impostorlabs.streamingradio.phone

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.PlaylistSource
import com.impostorlabs.streamingradio.data.StationCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Lists saved playlists with their import, refresh and removal actions. */
@OptIn(UnstableApi::class)
class PhonePlaylistCatalogActivity : AppCompatActivity() {
    private val catalogStore by lazy { StationCatalog.get(applicationContext) }
    private val catalogRefreshModel by lazy {
        ViewModelProvider(this)[RefreshModel::class.java]
    }
    private lateinit var catalogRows: LinearLayout
    private lateinit var catalogEmptyNotice: TextView
    private lateinit var catalogExportAllButton: Button
    private var pendingExportBody: String? = null
    private val exportAllLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri: Uri? ->
        val body = pendingExportBody
        pendingExportBody = null
        if (uri == null || body == null) return@registerForActivityResult
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            } ?: error("Could not open destination file")
        }.onSuccess {
            Toast.makeText(this, "Exported playlists (.m3u)", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, err.message ?: "Export failed", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = PhoneUi.CANVAS
        buildCatalogScreen()
        observeCatalogRefresh()
    }

    override fun onResume() {
        super.onResume()
        refreshCatalogScreen()
    }

    private fun buildCatalogScreen() {
        val catalogRoot = PhoneUi.column(this).apply {
            setBackgroundColor(PhoneUi.CANVAS)
        }
        val catalogContent = PhoneUi.column(this).apply {
            setPadding(catalogDp(20), catalogDp(12), catalogDp(20), catalogDp(16))
        }
        val catalogScroll = ScrollView(this).apply {
            addView(catalogContent, PhoneUi.centeredContentParams(this@PhonePlaylistCatalogActivity))
        }
        catalogRoot.addView(catalogScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val catalogHeader = PhoneUi.row(this)
        catalogHeader.addView(
            PhoneUi.heading(this, getString(R.string.phone_settings_playlists)),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        catalogHeader.addView(
            PhoneUi.button(this, getString(R.string.phone_settings_done), true) {
                finish()
            }.apply {
                setTextColor(AppearanceTheme.current(this@PhonePlaylistCatalogActivity).onAccent)
            }
        )
        catalogContent.addView(catalogHeader)
        catalogContent.addView(PhoneUi.gap(this, 12))
        val catalogActionRow = PhoneUi.row(this)
        catalogActionRow.addView(
            PhoneUi.button(this, getString(R.string.phone_directory_title), true) {
                startActivity(Intent(this, PhoneDirectoryActivity::class.java))
            }.apply {
                tag = "phone_playlists_browse_directory"
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = catalogDp(6)
            }
        )
        catalogActionRow.addView(
            PhoneUi.button(this, "+ Add playlist", false) {
                startActivity(Intent(this, PhoneImportActivity::class.java))
            }.apply {
                tag = "phone_playlists_add_playlist"
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = catalogDp(6)
            }
        )
        catalogContent.addView(catalogActionRow)
        catalogContent.addView(PhoneUi.gap(this, 8))
        catalogExportAllButton = PhoneUi.button(this, "Export all playlists (.m3u)", false) {
            val allStations = catalogStore.all()
            if (allStations.isEmpty()) {
                Toast.makeText(this, "No stations to export", Toast.LENGTH_SHORT).show()
            } else {
                pendingExportBody = PlaylistM3uCodec.format(allStations)
                exportAllLauncher.launch("streaming-radio-playlists.m3u")
            }
        }.apply {
            tag = "phone_playlists_export_all"
        }
        catalogContent.addView(catalogExportAllButton, LinearLayout.LayoutParams(-1, -2))
        catalogContent.addView(PhoneUi.gap(this, 8))

        catalogEmptyNotice = PhoneUi.text(
            this,
            "No saved playlists yet. Browse the public directory, add a hosted URL, or import an M3U file.",
            14f,
            true
        )
        catalogContent.addView(catalogEmptyNotice)
        catalogRows = PhoneUi.column(this)
        catalogContent.addView(catalogRows)

        ViewCompat.setOnApplyWindowInsetsListener(catalogRoot) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
        setContentView(catalogRoot)
        ViewCompat.requestApplyInsets(catalogRoot)
    }

    private fun observeCatalogRefresh() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                catalogRefreshModel.states.collect { refreshCatalogScreen() }
            }
        }
    }

    private fun refreshCatalogScreen() {
        if (!::catalogRows.isInitialized) return
        val savedPlaylists = catalogStore.playlists()
        catalogEmptyNotice.visibility = if (savedPlaylists.isEmpty()) View.VISIBLE else View.GONE
        catalogExportAllButton.visibility =
            if (catalogStore.all().isEmpty()) View.GONE else View.VISIBLE
        catalogRows.removeAllViews()
        for (source in savedPlaylists) {
            appendCatalogPlaylist(source)
        }
    }

    private fun appendCatalogPlaylist(source: PlaylistSource) {
        val refreshState =
            catalogRefreshModel.states.value[source.id] ?: RefreshModel.EntryState()
        val catalogRow = PhoneUi.row(this).apply {
            minimumHeight = catalogDp(72)
            setPadding(catalogDp(8), catalogDp(8), catalogDp(8), catalogDp(8))
        }
        val playlistSummary = PhoneUi.column(this).apply {
            isFocusable = true
            isClickable = true
            background = PhoneUi.rippleSurface(this@PhonePlaylistCatalogActivity, PhoneUi.CANVAS, 8)
            PhoneUi.exposeButtonRole(this)
            setOnClickListener {
                startActivity(
                    Intent(this@PhonePlaylistCatalogActivity, PhonePlaylistActivity::class.java)
                        .putExtra("source_id", source.id)
                )
            }
        }
        val playlistName = PhoneUi.text(this, source.name, 18f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        playlistSummary.addView(playlistName)

        val savedStationCount = catalogStore.sourceStations(source.id).size
        val countLabel = if (savedStationCount == 1) "1 station" else "$savedStationCount stations"
        val playlistDetailText = when {
            refreshState.busy -> "$countLabel · Refreshing…"
            refreshState.failed -> "Could not refresh · Keeping saved stations"
            source.isDirectory -> "$countLabel · Added from radio-browser.info"
            else -> "$countLabel · ${if (source.isLocal) "Local playlist" else "Hosted playlist"}"
        }
        val playlistDetail = PhoneUi.text(
            this,
            playlistDetailText,
            14f,
            muted = !refreshState.failed
        ).apply {
            if (refreshState.failed) setTextColor(PhoneUi.WARNING)
        }
        playlistSummary.addView(playlistDetail)
        catalogRow.addView(playlistSummary, LinearLayout.LayoutParams(0, -2, 1f))

        if (!source.isLocal) {
            val catalogRefreshSlot = FrameLayout(this).apply {
                background = PhoneUi.shape(
                    this@PhonePlaylistCatalogActivity,
                    PhoneUi.CONTROL,
                    12
                )
            }
            if (refreshState.busy) {
                val catalogRefreshProgress =
                    ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
                        isIndeterminate = true
                        indeterminateTintList = ColorStateList.valueOf(
                            AppearanceTheme.current(this@PhonePlaylistCatalogActivity).accent
                        )
                        contentDescription = "Refreshing ${source.name}"
                        tag = "phone_playlist_refresh_busy_${source.id}"
                    }
                catalogRefreshSlot.addView(
                    catalogRefreshProgress,
                    FrameLayout.LayoutParams(catalogDp(22), catalogDp(22), Gravity.CENTER)
                )
            } else {
                val catalogRefreshAction = PhoneUi.icon(
                    this,
                    R.drawable.phone_ic_artwork_refresh,
                    "Refresh ${source.name}",
                    size = 48
                ).apply {
                    tag = "phone_playlist_refresh_${source.id}"
                    setPadding(catalogDp(12), catalogDp(12), catalogDp(12), catalogDp(12))
                    setOnClickListener { catalogRefreshModel.refresh(catalogStore, source) }
                }
                catalogRefreshSlot.addView(
                    catalogRefreshAction,
                    FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
                )
            }
            catalogRow.addView(
                catalogRefreshSlot,
                LinearLayout.LayoutParams(catalogDp(48), catalogDp(48)).apply {
                    marginStart = catalogDp(12)
                }
            )
        }

        val catalogRemovalSlot = FrameLayout(this).apply {
            background = PhoneUi.shape(
                this@PhonePlaylistCatalogActivity,
                PhoneUi.CONTROL,
                12
            )
        }
        val catalogRemovalAction = PhoneUi.icon(
            this,
            R.drawable.phone_ic_delete,
            "Remove ${source.name}",
            size = 48
        ).apply {
            tag = "phone_playlist_remove_${source.id}"
            imageTintList = ColorStateList.valueOf(PhoneUi.WARNING)
            setPadding(catalogDp(12), catalogDp(12), catalogDp(12), catalogDp(12))
            setOnClickListener { confirmCatalogRemoval(source) }
        }
        catalogRemovalSlot.addView(
            catalogRemovalAction,
            FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
        )
        catalogRow.addView(
            catalogRemovalSlot,
            LinearLayout.LayoutParams(catalogDp(48), catalogDp(48)).apply {
                marginStart = catalogDp(if (source.isLocal) 12 else 8)
            }
        )
        catalogRows.addView(catalogRow)
        catalogRows.addView(PhoneUi.divider(this))
    }

    private fun confirmCatalogRemoval(source: PlaylistSource) {
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle("Remove playlist?")
            .setMessage("Remove \"${source.name}\"? Stations only in this playlist will be removed from your library.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Remove") { _, _ ->
                catalogRefreshModel.clear(source.id)
                catalogStore.removePlaylist(source.id)
                refreshCatalogScreen()
            }
            .create()
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(PhoneUi.WARNING)
    }

    private fun catalogDp(value: Int) = PhoneUi.dp(this, value)

    class RefreshModel : ViewModel() {
        data class EntryState(val busy: Boolean = false, val failed: Boolean = false)

        val states = MutableStateFlow<Map<String, EntryState>>(emptyMap())

        fun clear(sourceId: String) {
            states.value = states.value - sourceId
        }

        fun refresh(repo: StationCatalog, source: PlaylistSource) {
            if (source.isLocal || states.value[source.id]?.busy == true) return
            states.value = states.value + (source.id to EntryState(busy = true))
            viewModelScope.launch {
                try {
                    repo.savePlaylist(source.name, source.url, source.id)
                    states.value = states.value - source.id
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    states.value = states.value + (source.id to EntryState(failed = true))
                }
            }
        }
    }
}
