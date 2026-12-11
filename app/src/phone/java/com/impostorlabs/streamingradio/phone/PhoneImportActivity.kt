package com.impostorlabs.streamingradio.phone

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.CatalogLimits
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.StationArtworkStore
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader.ArtworkRequest
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Previews local playlists and saves local or hosted sources to the phone library. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneImportActivity : PhonePlaybackActivity() {
    override val showMiniPlayer = false
    override val hideDockWhenKeyboardOpen = true
    private lateinit var headerTitle: TextView
    private lateinit var urlGroup: LinearLayout
    private lateinit var localGroup: LinearLayout
    private var welcomeBanner: View? = null
    private lateinit var urlField: EditText
    private lateinit var urlNameField: EditText
    private lateinit var localNameField: EditText
    private lateinit var fileName: TextView
    private lateinit var fileSummary: TextView
    private lateinit var previewRows: LinearLayout
    private lateinit var message: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var chooseInitialFileButton: Button
    private lateinit var chooseFileButton: Button
    private lateinit var importFileButton: Button
    private lateinit var addUrlButton: Button
    private lateinit var cancelButton: TextView
    private val previewBindings = mutableListOf<PreviewRow>()
    private var previewPreloadJob: Job? = null
    private var previewPreloadSnapshot: ImportPreview? = null
    private var activeOperation: Job? = null
    private var pendingDocumentUri: Uri? = null
    private val importState by lazy { ViewModelProvider(this)[PhoneImportState::class.java] }
    private var busy = false
    private var committingLocalPlaylist = false
    private var restoredUrl = ""
    private var restoredUrlName = ""
    private var restoredLocalName = ""

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy && !isFinishing && !isDestroyed) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some providers grant only temporary access. Reading can still succeed;
                // restoration will offer an actionable error if access later expires.
            }
            readPickedFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        restoredUrl = savedInstanceState?.getString(STATE_URL).orEmpty().take(CatalogLimits.MAX_URL)
        restoredUrlName = savedInstanceState?.getString(STATE_URL_NAME).orEmpty().take(CatalogLimits.MAX_NAME)
        restoredLocalName = savedInstanceState?.getString(STATE_LOCAL_NAME).orEmpty().take(CatalogLimits.MAX_NAME)
        val restoredDocument = savedInstanceState?.getString(STATE_DOCUMENT_URI)
            ?.takeIf { it.isNotBlank() && it.length <= CatalogLimits.MAX_URL }
            ?.let(Uri::parse)
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                cancelAndFinish()
            }
        })
        if (importState.preview == null) {
            (importState.documentUri ?: restoredDocument)?.let(::readPickedFile)
        }
    }

    override fun onStart() {
        super.onStart()
        startPreviewPreload()
    }

    override fun onStop() {
        cancelPreviewPreload()
        super.onStop()
    }

    override fun onDestroy() {
        activeOperation?.cancel()
        cancelPreviewPreload()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::urlField.isInitialized) outState.putString(STATE_URL, urlField.text.toString().take(CatalogLimits.MAX_URL))
        if (::urlNameField.isInitialized) outState.putString(STATE_URL_NAME, urlNameField.text.toString().take(CatalogLimits.MAX_NAME))
        if (::localNameField.isInitialized) outState.putString(STATE_LOCAL_NAME, localNameField.text.toString().take(CatalogLimits.MAX_NAME))
        // Keep the accepted selection when a replacement is still being read.
        // Playlist bodies remain in memory only and never enter saved instance state.
        (importState.documentUri ?: pendingDocumentUri)?.toString()
            ?.takeIf { it.length <= CatalogLimits.MAX_URL }
            ?.let { outState.putString(STATE_DOCUMENT_URI, it) }
        super.onSaveInstanceState(outState)
    }

    override fun buildBody(): View {
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CANVAS)
            addView(createImportHeader())
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
            addView(createHostedForm())
            addView(createLocalForm())
        }
        message = label("", 14f, PhoneUi.WARNING).apply {
            setPadding(0, dp(12), 0, dp(16))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            doAfterTextChanged { value ->
                val visible = !value.isNullOrBlank()
                visibility = if (visible) View.VISIBLE else View.GONE
                if (visible && ::scrollView.isInitialized) {
                    scrollView.post { scrollView.smoothScrollTo(0, message.bottom) }
                }
            }
        }
        content.addView(message)
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            addView(content, PhoneUi.centeredContentParams(this@PhoneImportActivity))
        }
        screen.addView(scrollView, LinearLayout.LayoutParams(-1, 0, 1f))
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        renderSelectedFile()
        return screen
    }

    private fun createImportHeader(): FrameLayout {
        val header = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                cancelButton.measure(
                    View.MeasureSpec.makeMeasureSpec(View.MeasureSpec.getSize(widthMeasureSpec), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val inset = maxOf(dp(56), cancelButton.measuredWidth) + dp(8)
                headerTitle.setPadding(inset, 0, inset, 0)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            minimumHeight = dp(56)
        }
        cancelButton = TextView(this).apply {
            text = "Cancel"
            textSize = 16f
            setTextColor(TEXT)
            gravity = Gravity.CENTER
            minimumWidth = dp(56)
            minimumHeight = dp(48)
            background = PhoneUi.rippleSurface(this@PhoneImportActivity, CANVAS, 12)
            isClickable = true
            isFocusable = true
            setOnClickListener { cancelAndFinish() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                    info.isClickable = host.isClickable
                    info.isEnabled = host.isEnabled
                }
            })
        }
        headerTitle = label("Add playlist", 20f, TEXT, true).apply {
            gravity = Gravity.CENTER
            ViewCompat.setAccessibilityHeading(this, true)
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isHeading = true
                }
            })
        }
        header.addView(headerTitle, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        header.addView(cancelButton, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        return header
    }

    private fun cancelAndFinish() {
        if (committingLocalPlaylist) return
        activeOperation?.cancel()
        cancelPreviewPreload()
        finish()
    }

    private fun createHostedForm(): LinearLayout {
        urlGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val theme = AppearanceTheme.current(this)
        val banner = PhoneUi.row(this).apply {
            tag = "phone_import_welcome_banner"
            background = rounded(CARD_SURFACE, CARD_BORDER, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            gravity = Gravity.TOP
            visibility = if (repo.all().isEmpty()) View.VISIBLE else View.GONE
        }
        val infoBadge = TextView(this).apply {
            text = "i"
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.onAccent)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.accent)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        banner.addView(infoBadge, LinearLayout.LayoutParams(dp(20), dp(20)).apply {
            topMargin = dp(2)
            marginEnd = dp(10)
        })
        banner.addView(
            label(getString(R.string.phone_import_welcome_banner), 13.5f, MUTED).apply {
                setLineSpacing(0f, 1.2f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        welcomeBanner = banner
        urlGroup.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val hostedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD_SURFACE, CARD_BORDER, 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val urlCaption = label("Playlist URL", 14f, MUTED, true)
        hostedCard.addView(urlCaption)
        urlField = field("https://example.com/playlist.m3u", "Playlist URL", CatalogLimits.MAX_URL).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_NEXT
            setText(restoredUrl)
            doAfterTextChanged {
                if (::scrollView.isInitialized && this@PhoneImportActivity.message.text.isNotEmpty()) {
                    this@PhoneImportActivity.message.text = ""
                }
            }
        }
        urlCaption.labelFor = urlField.id
        hostedCard.addView(urlField, fieldParams())
        val nameCaption = label("Name (optional)", 14f, MUTED, true).apply {
            setPadding(0, dp(12), 0, 0)
        }
        hostedCard.addView(nameCaption)
        urlNameField = field("", "Hosted playlist name", CatalogLimits.MAX_NAME).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(restoredUrlName)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    saveUrlPlaylist()
                    true
                } else false
            }
        }
        nameCaption.labelFor = urlNameField.id
        hostedCard.addView(urlNameField, fieldParams())
        addUrlButton = textButton("Add playlist", primary = true) { saveUrlPlaylist() }
        hostedCard.addView(addUrlButton, actionParams(top = 14))
        hostedCard.addView(label(
            "Hosted playlists refresh. A saved copy stays available if refresh fails.", 13.5f, MUTED
        ).apply { setPadding(0, dp(10), 0, 0) })
        urlGroup.addView(hostedCard, LinearLayout.LayoutParams(-1, -2))

        val localCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD_SURFACE, CARD_BORDER, 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        localCard.addView(label("Or import a local file", 17f, TEXT, true))
        chooseInitialFileButton = textButton("Choose M3U file", primary = false, outlined = true) { openPicker() }
        localCard.addView(chooseInitialFileButton, actionParams(top = 12))
        localCard.addView(label("Saved on this device. Original file changes are not synced.", 13.5f, MUTED).apply {
            setPadding(0, dp(10), 0, 0)
        })
        urlGroup.addView(localCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        return urlGroup
    }

    private fun createLocalForm(): LinearLayout {
        localGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val fileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = PhoneUi.shape(this@PhoneImportActivity, SURFACE, 12)
        }
        fileName = label("", 16f, TEXT, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        fileCard.addView(fileName)
        fileSummary = label("", 14f, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fileCard.addView(fileSummary)
        localGroup.addView(fileCard, LinearLayout.LayoutParams(-1, -2))
        val nameCaption = label("Name (optional)", 14f, MUTED, true).apply {
            setPadding(0, dp(8), 0, 0)
        }
        localGroup.addView(nameCaption)
        localNameField = field("", "Local playlist name", CatalogLimits.MAX_NAME).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(restoredLocalName)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    saveLocalPlaylist()
                    true
                } else false
            }
        }
        nameCaption.labelFor = localNameField.id
        localGroup.addView(localNameField, fieldParams())
        previewRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        localGroup.addView(previewRows)
        localGroup.addView(label(
            "A copy will be saved on this device. The original file stays unchanged.", 14f, MUTED
        ).apply { setPadding(0, dp(8), 0, 0) })
        chooseFileButton = textButton("Choose another file", primary = false, outlined = true) { openPicker() }
        localGroup.addView(chooseFileButton, actionParams(top = 8))
        importFileButton = textButton("Import playlist", primary = true) { saveLocalPlaylist() }
        localGroup.addView(importFileButton, actionParams(top = 8))
        return localGroup
    }

    private fun openPicker() {
        if (busy) return
        filePicker.launch(arrayOf(
            "audio/x-mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "application/vnd.apple.mpegurl",
            "text/*",
            "application/octet-stream",
            "*/*"
        ))
    }

    private suspend fun readPreview(uri: Uri): ImportPreview = readPhoneImportPreview(
        readName = { signal -> displayName(uri, signal) ?: "M3U file" },
        openStream = { signal ->
            val descriptor = contentResolver.openAssetFileDescriptor(uri, "r", signal)
                ?: throw FileNotFoundException("Could not open the selected file.")
            try {
                descriptor.createInputStream()
            } catch (failure: Exception) {
                runCatching { descriptor.close() }
                throw failure
            }
        }
    )

    private fun readPickedFile(uri: Uri) {
        if (busy || isFinishing || isDestroyed) return
        cancelPreviewPreload()
        pendingDocumentUri = uri
        setBusy(true)
        message.text = "Reading file…"
        activeOperation = lifecycleScope.launch {
            try {
                val preview = readPreview(uri)
                currentCoroutineContext().ensureActive()
                if (isFinishing || isDestroyed) return@launch
                importState.preview = preview
                importState.documentUri = uri
                if (localNameField.text.isNullOrBlank()) {
                    localNameField.setText(
                        preview.name.substringBeforeLast('.', preview.name)
                            .take(CatalogLimits.MAX_NAME)
                    )
                }
                renderSelectedFile()
                message.text = ""
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isFinishing && !isDestroyed) {
                    message.text = phoneImportErrorMessage(
                        failure,
                        "Could not read this M3U file. Choose the file again or select another file."
                    )
                }
            } finally {
                pendingDocumentUri = null
                activeOperation = null
                if (!isFinishing && !isDestroyed) {
                    setBusy(false)
                    startPreviewPreload()
                }
            }
        }
    }

    private data class PreviewRow(
        val station: RadioStation,
        val container: LinearLayout,
        val initials: TextView,
        val image: ImageView
    )

    private fun createPreviewRow(station: RadioStation): PreviewRow {
        val initials = label(previewInitials(station.title), 14f, TEXT, true).apply {
            gravity = Gravity.CENTER
        }
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val artwork = createPreviewArtworkContainer(initials, image)
        val caption = label(station.title, 16f, TEXT).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            addView(artwork, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginStart = dp(4)
                marginEnd = dp(12)
            })
            addView(caption, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return PreviewRow(station, row, initials, image)
    }

    private fun createPreviewArtworkContainer(
        initials: TextView,
        image: ImageView
    ): FrameLayout = FrameLayout(this).apply {
        background = PhoneUi.shape(this@PhoneImportActivity, SURFACE, 8)
        clipToOutline = true
        addView(initials, FrameLayout.LayoutParams(-1, -1))
        addView(image, FrameLayout.LayoutParams(-1, -1))
    }

    private fun previewInitials(title: String): String = title
        .split(Regex("\\s+"))
        .mapNotNull { word -> word.firstOrNull(Char::isLetter) }
        .take(2)
        .joinToString("")
        .uppercase()
        .ifBlank { "FM" }

    private fun emptyArtworkRequest() = ArtworkRequest(
        primary = null,
        fallback = null,
        placeholderResId = android.R.color.transparent
    )

    private fun previewArtworkRequest(station: RadioStation, uri: Uri?): ArtworkRequest {
        if (uri == null) return emptyArtworkRequest()
        return ArtworkRequest(
            primary = null,
            fallback = uri,
            placeholderResId = R.drawable.station_artwork_fallback,
            fallbackDrawable = PhoneStationArtwork(station.title)
        )
    }

    private fun bindArtwork(request: ArtworkRequest, destination: ImageView) {
        BitmapArtworkLoader.into(
            scope = lifecycleScope,
            request = request,
            target = destination
        )
    }

    private fun bindPreviewArtwork(row: PreviewRow, request: ArtworkRequest) {
        val hasSource = request.primary != null || request.fallback != null
        row.initials.visibility = if (hasSource) View.GONE else View.VISIBLE
        row.image.visibility = if (hasSource) View.VISIBLE else View.GONE
        bindArtwork(request = request, destination = row.image)
    }

    private fun clearPreviewRows() {
        // An empty binding cancels the previous load and invalidates its delivery.
        previewBindings.forEach { row ->
            bindArtwork(request = emptyArtworkRequest(), destination = row.image)
        }
        previewBindings.clear()
        if (::previewRows.isInitialized) previewRows.removeAllViews()
    }

    private fun renderSelectedFile() {
        cancelPreviewPreload()
        clearPreviewRows()
        val selected = importState.preview
        urlGroup.visibility = if (selected == null) View.VISIBLE else View.GONE
        localGroup.visibility = if (selected == null) View.GONE else View.VISIBLE
        headerTitle.text = if (selected == null) "Add playlist" else "Import local playlist"
        if (selected == null) return

        fileName.text = selected.name
        fileSummary.text = "${selected.parsed.stations.size} stations found"
        val preferences = AppPreferences(this)
        selected.parsed.stations.take(PREVIEW_LIMIT).forEachIndexed { index, station ->
            if (index > 0) {
                previewRows.addView(
                    View(this).apply { setBackgroundColor(BORDER) },
                    LinearLayout.LayoutParams(-1, dp(1))
                )
            }
            val row = createPreviewRow(station)
            previewRows.addView(row.container, LinearLayout.LayoutParams(-1, -2))
            previewBindings.add(row)
            bindPreviewArtwork(
                row = row,
                request = previewArtworkRequest(station, previewLogoUri(station, preferences))
            )
        }
        importFileButton.isEnabled = !busy
        startPreviewPreload()
    }

    private fun startPreviewPreload() {
        if (busy || isFinishing || isDestroyed) return
        val selected = importState.preview ?: return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (previewPreloadSnapshot === selected && previewPreloadJob?.isActive == true) return
        cancelPreviewPreload()
        val stations = selected.parsed.stations.take(PREVIEW_LIMIT)
        if (stations.isEmpty()) return

        previewPreloadSnapshot = selected
        previewPreloadJob = lifecycleScope.launch {
            StationArtworkStore.preloadPreview(applicationContext, stations) { station ->
                if (importState.preview === selected && previewPreloadSnapshot === selected &&
                    !isFinishing && !isDestroyed
                ) {
                    refreshPreviewArtwork(station)
                }
            }
        }
    }

    private fun refreshPreviewArtwork(station: RadioStation) {
        val cached = StationArtworkStore.file(
            applicationContext,
            PlaylistM3uCodec.stableKey(station.channelId)
        ) ?: return
        val uri = Uri.fromFile(cached)
        previewBindings.forEach { row ->
            if (row.station.channelId == station.channelId) {
                bindPreviewArtwork(row, previewArtworkRequest(station, uri))
            }
        }
    }

    private fun cancelPreviewPreload() {
        previewPreloadJob?.cancel()
        previewPreloadJob = null
        previewPreloadSnapshot = null
    }

    private fun previewLogoUri(station: RadioStation, preferences: AppPreferences): Uri? {
        val custom = preferences.customArtworkPath(station.channelId)?.let(::File)
        if (custom?.isFile == true) return Uri.fromFile(custom)
        if (!preferences.onlineArtworkEnabled || StationArtworkStore.isGeneric(this, station)) {
            return null
        }
        if (StationArtworkStore.hasDownloaded(this, station)) {
            return StationArtworkStore.file(this, PlaylistM3uCodec.stableKey(station.channelId))
                ?.let(Uri::fromFile)
        }
        return station.artworkLink?.takeIf(String::isNotBlank)?.let(Uri::parse)
    }

    private fun displayName(uri: Uri, signal: CancellationSignal): String? = contentResolver.query(
        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal
    )?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }

    private fun saveUrlPlaylist() {
        if (busy) return
        val url = urlField.text.toString().trim()
        if (url.isBlank()) {
            message.text = "Enter a playlist URL first."
            urlField.requestFocus()
            return
        }
        val name = urlNameField.text.toString().trim()
        persistPlaylist(
            progress = "Validating and adding playlist…",
            failureMessage = "Could not add playlist. Check the URL and try again."
        ) {
            // The catalog checks cancellation before publication. Its shared
            // downloader owns transport cleanup; no non-cancellable context
            // surrounds hosted preparation here.
            repo.savePlaylist(name, url)
        }
    }

    private fun saveLocalPlaylist() {
        val preview = importState.preview ?: return
        if (busy) return
        val suggestedName = preview.name.substringBeforeLast('.', preview.name)
            .ifBlank { "Imported playlist" }
            .take(CatalogLimits.MAX_NAME)
        val name = localNameField.text.toString().trim().ifBlank { suggestedName }
        val body = preview.parsed.body
        persistPlaylist(
            progress = "Importing playlist…",
            failureMessage = "Could not save this playlist. Check available device storage and try again.",
            atomicLocalSave = true
        ) {
            repo.saveLocalPlaylistAsync(name, body)
        }
    }

    private fun persistPlaylist(
        progress: String,
        failureMessage: String,
        atomicLocalSave: Boolean = false,
        save: suspend () -> Unit
    ) {
        cancelPreviewPreload()
        setBusy(true)
        message.text = progress
        activeOperation = lifecycleScope.launch {
            try {
                currentCoroutineContext().ensureActive()
                if (atomicLocalSave) {
                    // The file has already been read and previewed. The catalog
                    // exposes its bounded local save as one transaction, including
                    // revalidation and rollback, so guard only that API call.
                    committingLocalPlaylist = true
                    cancelButton.isEnabled = false
                    withContext(NonCancellable) {
                        save()
                    }
                } else {
                    save()
                }
                currentCoroutineContext().ensureActive()
                if (!isFinishing && !isDestroyed) finish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isFinishing && !isDestroyed) {
                    message.text = phoneImportErrorMessage(failure, failureMessage)
                }
            } finally {
                committingLocalPlaylist = false
                activeOperation = null
                if (!isFinishing && !isDestroyed) {
                    setBusy(false)
                    startPreviewPreload()
                }
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        listOf(
            addUrlButton, chooseInitialFileButton, chooseFileButton,
            urlField, urlNameField, localNameField
        ).forEach {
            it.isEnabled = !value
            it.alpha = if (value) 0.5f else 1f
        }
        cancelButton.isEnabled = !committingLocalPlaylist
        cancelButton.alpha = if (committingLocalPlaylist) 0.5f else 1f
        val canImport = !value && importState.preview != null
        importFileButton.isEnabled = canImport
        importFileButton.alpha = if (canImport) 1f else 0.5f
    }

    private fun field(hintText: String, description: String, maximum: Int) = EditText(this).apply {
        id = View.generateViewId()
        hint = hintText
        contentDescription = description
        textSize = 16f
        setTextColor(TEXT)
        setHintTextColor(MUTED)
        setSingleLine(true)
        filters = arrayOf(InputFilter.LengthFilter(maximum))
        minimumHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = PhoneUi.fieldBackground(this@PhoneImportActivity, AppearanceTheme.current(this@PhoneImportActivity).accent, 12)
    }

    private fun fieldParams() = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(6)
    }

    private fun label(value: String, size: Float, color: Int, medium: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
            if (medium) setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    private fun textButton(
        caption: String,
        primary: Boolean,
        outlined: Boolean = false,
        click: () -> Unit
    ) = Button(this).apply {
        text = caption
        textSize = 16f
        isAllCaps = false
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        minimumHeight = dp(48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { click() }
        val theme = AppearanceTheme.current(this@PhoneImportActivity)
        backgroundTintList = null
        background = when {
            primary -> PhoneUi.rippleSurface(this@PhoneImportActivity, theme.accent, radius = 24, darkRipple = true)
            outlined -> PhoneUi.rippleSurface(this@PhoneImportActivity, FIELD, radius = 24, strokeColor = BORDER)
            else -> PhoneUi.rippleSurface(this@PhoneImportActivity, CONTROL, radius = 24, strokeColor = BORDER)
        }
        setTextColor(if (primary) theme.onAccent else TEXT)
    }

    private fun actionParams(top: Int) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
    }

    private fun rounded(color: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    companion object {
        private const val PREVIEW_LIMIT = 3
        private const val STATE_URL = "phone_import_url"
        private const val STATE_URL_NAME = "phone_import_url_name"
        private const val STATE_LOCAL_NAME = "phone_import_local_name"
        private const val STATE_DOCUMENT_URI = "phone_import_document_uri"
        private const val CANVAS = 0xff0d0e12.toInt()
        private const val SURFACE = 0xff20252c.toInt()
        private const val CARD_SURFACE = 0xff1c1f24.toInt()
        private const val CARD_BORDER = 0xff2e343e.toInt()
        private const val CONTROL = 0xff333a43.toInt()
        private const val FIELD = 0xff15191e.toInt()
        private const val TEXT = 0xfff4f5f7.toInt()
        private const val MUTED = 0xffbdc6d0.toInt()
        private const val BORDER = 0xff778390.toInt()
    }
}

/**
 * Reads and parses off Main. A separate cancellation child closes an active
 * stream even when a document provider's read ignores thread interruption.
 * Structured concurrency waits for cleanup before this operation completes.
 */
internal suspend fun readPhoneImportPreview(
    readName: (CancellationSignal) -> String,
    openStream: (CancellationSignal) -> InputStream
): ImportPreview = coroutineScope {
    val signal = CancellationSignal()
    val activeInput = AtomicReference<InputStream?>()
    val caller = currentCoroutineContext()
    val closeWhenCancelled = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { activeInput.getAndSet(null)?.close() }
                runCatching { signal.cancel() }
            }
        }
    }
    try {
        runInterruptible(Dispatchers.IO) {
            caller.ensureActive()
            val name = readName(signal)
            caller.ensureActive()
            val input = openStream(signal)
            activeInput.set(input)
            try {
                input.use {
                    // Also closes a stream returned after cancellation raced
                    // with the provider's open operation.
                    caller.ensureActive()
                    val bytes = try {
                        PhoneM3uFile.read(it)
                    } catch (error: IOException) {
                        caller.ensureActive()
                        throw error
                    }
                    caller.ensureActive()
                    val parsed = PhoneM3uFile.parse(bytes)
                    caller.ensureActive()
                    ImportPreview(name, parsed)
                }
            } finally {
                activeInput.compareAndSet(input, null)
            }
        }
    } finally {
        closeWhenCancelled.cancel()
    }
}

/** Never exposes raw exception text, source URLs, or provider response bodies. */
internal fun phoneImportErrorMessage(
    failure: Throwable,
    fallback: String = "Could not import this playlist. Check the source and try again."
): String {
    val causes = generateSequence(failure) { it.cause }.take(8).toList()
    val details = causes.map { it.message.orEmpty() }
    fun mentions(value: String) = details.any { it.contains(value, ignoreCase = true) }
    val httpCode = causes.filterIsInstance<SafeHttp.HttpStatusException>()
        .firstOrNull()?.statusCode
        ?: details.firstNotNullOfOrNull {
            Regex("\\bHTTP\\s+(\\d{3})\\b", RegexOption.IGNORE_CASE)
                .find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
    val advice = when {
        httpCode == 401 || httpCode == 403 ->
            "The playlist provider denied access. Ask the provider for an accessible HTTPS playlist link."
        httpCode == 404 || httpCode == 410 ->
            "The playlist was not found. Check the URL or ask the provider for a current link."
        httpCode == 408 || httpCode == 504 ->
            "The playlist provider took too long to respond. Check your connection and try again."
        httpCode == 429 ->
            "The playlist provider is receiving too many requests. Wait a few minutes and try again."
        httpCode != null && httpCode >= 500 ->
            "The playlist provider is temporarily unavailable. Try again later."
        httpCode != null ->
            "The playlist provider could not return the file. Check the URL or contact the provider."
        causes.any { it is SocketTimeoutException } ->
            "The request timed out. Check your internet connection and try again."
        causes.any { it is SSLException } ->
            "A secure connection to the playlist provider could not be established. Check the HTTPS URL or contact the provider."
        causes.any {
            it is UnknownHostException || it is ConnectException ||
                it is NoRouteToHostException || it is SocketException
        } ->
            "Could not connect to the playlist provider. Check your internet connection and the URL, then try again."
        causes.any { it is SecurityException || it is FileNotFoundException } ->
            "Could not open the selected file. Choose it again to grant access, or select another file."
        causes.any { it is IllegalArgumentException } && mentions("HTTPS") ->
            "Enter a valid HTTPS playlist URL without embedded sign-in details, then try again."
        mentions("already saved") ->
            "This playlist is already saved. Open the existing playlist or enter a different URL."
        mentions("HLS") ->
            "This file is an HLS stream, not a station playlist. Choose an M3U file containing playable station entries."
        mentions("UTF-8") ->
            "This playlist is not valid UTF-8 text. Save it as a UTF-8 M3U file and try again."
        mentions("playable station") ->
            "No playable station entries were found. Choose an M3U station playlist or check the hosted URL."
        mentions("At most") && mentions("playlists") ->
            "The playlist limit has been reached. Remove an unused playlist and try again."
        mentions("Combined playlists") ->
            "This import would exceed the library's station limit. Remove an unused playlist or choose a smaller file."
        mentions("exceeds") || mentions("too large") ->
            "This playlist exceeds the supported import limits. Choose a smaller M3U playlist and try again."
        causes.any { it is IllegalArgumentException || it is java.nio.charset.CharacterCodingException } ->
            "This source could not be read as an M3U station playlist. Check the file format or hosted URL and try again."
        else -> fallback
    }
    return "$advice Your saved playlists are unchanged."
}

internal class PhoneImportState : ViewModel() {
    var preview: ImportPreview? = null
    var documentUri: Uri? = null
}

internal data class ImportPreview(val name: String, val parsed: PhoneM3uFile.Parsed)
