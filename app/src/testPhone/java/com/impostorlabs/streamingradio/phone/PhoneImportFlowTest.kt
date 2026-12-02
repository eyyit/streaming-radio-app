package com.impostorlabs.streamingradio.phone

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistSource
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ContentProviderController

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneImportFlowTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: StationCatalog
    private lateinit var originalSources: Set<String>
    private var priorOnlineArtwork = true
    private val temporaryFiles = mutableListOf<File>()
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<PhoneImportActivity>>()
    private val additionalCatalogs = mutableListOf<StationCatalog>()

    @Before fun isolatePlaylistState() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        repo = StationCatalog.get(context)
        originalSources = repo.playlists().map { it.id }.toSet()
        priorOnlineArtwork = AppPreferences(context).onlineArtworkEnabled
        AppPreferences(context).onlineArtworkEnabled = false
    }

    @After fun restoreFixturesAndPreferences() {
        controllers.forEach { runCatching { it.stop().destroy() } }
        additionalCatalogs.forEach { catalog ->
            catalog.playlists().filterNot { it.id in originalSources }
                .forEach { catalog.removePlaylist(it.id) }
        }
        repo.playlists().filterNot { it.id in originalSources }.forEach { repo.removePlaylist(it.id) }
        AppPreferences(context).onlineArtworkEnabled = priorOnlineArtwork
        temporaryFiles.forEach { it.delete() }
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        StationCatalog.resetForTest()
    }

    @Test fun localPreviewDoesNotSaveUntilExplicitImportAndPreservesSourceOrder() {
        val body = playlist("One", "Two", "Three", "Four")
        val fixture = fixture("stations.m3u", body)
        val before = repo.playlists().map { it.id }
        val host = launch()
        selectDocument(host.get(), fixture.uri)

        await(host.get()) { title(host.get()) == "Import local playlist" }
        assertNotNull(text(host.get(), "4 stations found"))
        listOf("One", "Two", "Three").forEach { row ->
            assertNotNull("Preview should show source-order row $row", text(host.get(), row))
        }
        assertTrue("Preview is limited to the first three entries",
            text(host.get(), "Four") == null)
        assertEquals("File selection must leave existing playlist state unchanged", before, repo.playlists().map { it.id })
        assertEquals(body, fixture.file.readText(Charsets.UTF_8))
        assertEquals(0, fixture.provider.writeAttempts)

        button(host.get(), "Import playlist").performClick()
        await(host.get()) { host.get().isFinishing }

        val imported = repo.playlists().filterNot { it.id in originalSources }
        assertEquals(1, imported.size)
        assertEquals(listOf("One", "Two", "Three", "Four"),
            repo.sourceStations(imported.single().id).map { it.title })
        assertEquals(body, fixture.file.readText(Charsets.UTF_8))
        assertEquals(0, fixture.provider.writeAttempts)
    }

    @Test fun invalidSecondFileKeepsTheExistingPreviewAndUnsavedLibrary() {
        val firstBody = playlist("Keep one", "Keep two")
        val valid = fixture("first.m3u", firstBody)
        val invalid = fixture("broken.m3u", "#EXTM3U\n#EXT-X-TARGETDURATION:6\n")
        val before = repo.playlists().map { it.id }
        val host = launch()
        selectDocument(host.get(), valid.uri)
        await(host.get()) { title(host.get()) == "Import local playlist" }
        assertEquals(before, repo.playlists().map { it.id })

        selectDocument(host.get(), invalid.uri)
        await(host.get()) { containsText(host.get(), "Could not open") ||
            containsText(host.get(), "HLS") || containsText(host.get(), "playable station") }

        assertEquals("Import local playlist", title(host.get()))
        assertNotNull(text(host.get(), "first.m3u"))
        assertNotNull(text(host.get(), "2 stations found"))
        assertTrue(button(host.get(), "Import playlist").isEnabled)
        assertEquals("A failed replacement must not save anything", before, repo.playlists().map { it.id })
    }

    @Test fun blankAndInvalidHostedUrlKeepFieldsAndExistingLibrary() {
        repo.saveLocalPlaylist("Existing", playlist("Saved"))
        val before = repo.playlists().map { it.id }
        val host = launch()
        val activity = host.get()
        button(activity, "Add playlist").performClick()
        assertEquals("", field(activity, "Playlist URL").text.toString())
        assertNotNull(text(activity, "Enter a playlist URL first."))
        assertEquals(View.VISIBLE, text(activity, "Enter a playlist URL first.")!!.visibility)

        field(activity, "Playlist URL").setText("http://not-https.invalid/list.m3u")
        field(activity, "Hosted playlist name").setText("Keep my name")
        button(activity, "Add playlist").performClick()
        await(activity) { containsText(activity, "HTTPS") }

        assertEquals("http://not-https.invalid/list.m3u", field(activity, "Playlist URL").text.toString())
        assertEquals("Keep my name", field(activity, "Hosted playlist name").text.toString())
        assertEquals(before, repo.playlists().map { it.id })
    }

    @Test fun selectedPreviewAndBothNamesSurviveActivityRecreation() {
        val body = playlist("Rotation one", "Rotation two")
        val fixture = fixture("rotation.m3u", body)
        val host = launch()
        field(host.get(), "Playlist URL").setText("https://preserved.example/feed.m3u")
        field(host.get(), "Hosted playlist name").setText("Hosted draft")
        selectDocument(host.get(), fixture.uri)
        await(host.get()) { title(host.get()) == "Import local playlist" }
        field(host.get(), "Local playlist name").setText("Local draft")

        val recreated = host.recreate()
        controllers.remove(host)
        controllers.add(recreated)
        val activity = recreated.get()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("Import local playlist", title(activity))
        assertNotNull(text(activity, "rotation.m3u"))
        assertNotNull(text(activity, "2 stations found"))
        assertEquals("Local draft", field(activity, "Local playlist name").text.toString())
        assertEquals(body, fixture.file.readText(Charsets.UTF_8))
        assertTrue(button(activity, "Import playlist").isEnabled)
        assertEquals("https://preserved.example/feed.m3u",
            field(activity, "Playlist URL").text.toString())
        assertEquals("Hosted draft", field(activity, "Hosted playlist name").text.toString())
    }

    @Test fun largeTextPreviewKeepsItsHeadingAndFileInformationVisible() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            val host = launch()
            selectDocument(host.get(), fixture("large-text.m3u", playlist("One", "Two")).uri)
            await(host.get()) { title(host.get()) == "Import local playlist" }
            val activity = host.get()
            assertEquals(1.8f, activity.resources.configuration.fontScale, .01f)
            val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val density = activity.resources.displayMetrics.density
            root.measure(View.MeasureSpec.makeMeasureSpec((393 * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((753 * density).toInt(), View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            val clipped = listOf("Import local playlist", "large-text.m3u", "2 stations found")
                .map { text(activity, it)!! }.filter {
                    val layout = it.layout
                    val parent = it.parent as View
                    layout == null || layout.lineCount == 0 ||
                        layout.getLineBottom(layout.lineCount - 1) + it.compoundPaddingTop +
                            it.compoundPaddingBottom > it.height ||
                        it.bottom + parent.paddingBottom > parent.height
                }.map { it.text.toString() }
            assertTrue("Preview text must remain visible at 1.8x: $clipped", clipped.isEmpty())
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun localImportUsesTheSuspendingSaveApiAndCapturesTheFormBeforeSaving() {
        val body = playlist("Async station")
        val host = launch()
        val activity = host.get()
        selectDocument(activity, fixture("async.m3u", body).uri)
        await(activity) { title(activity) == "Import local playlist" }
        field(activity, "Local playlist name").setText("Local draft")

        val enteredCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val commitThreadIsMain = AtomicBoolean(true)
        val basePrefs = context.getSharedPreferences("playlist_library", android.content.Context.MODE_PRIVATE)
        val blockingPrefs = object : android.content.SharedPreferences by basePrefs {
            override fun edit(): android.content.SharedPreferences.Editor {
                val delegateEditor = basePrefs.edit()
                return object : android.content.SharedPreferences.Editor by delegateEditor {
                    override fun commit(): Boolean {
                        commitThreadIsMain.set(Looper.myLooper() == Looper.getMainLooper())
                        enteredCommit.countDown()
                        check(releaseCommit.await(10, TimeUnit.SECONDS)) {
                            "Test did not release the blocked local playlist commit"
                        }
                        return delegateEditor.commit()
                    }
                }
            }
        }
        val wrappedContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                if (name == "playlist_library") blockingPrefs else super.getSharedPreferences(name, mode)
        }
        val catalog = StationCatalog(wrappedContext) { error("Unexpected remote fetch") }
        additionalCatalogs += catalog
        installCatalog(activity, catalog)

        try {
            button(activity, "Import playlist").performClick()
            assertTrue("Local save must suspend onto the persistence worker", enteredCommit.await(5, TimeUnit.SECONDS))
            assertFalse("Local save must execute off the Main thread", commitThreadIsMain.get())

            assertFalse(activity.isFinishing)
            assertFalse(button(activity, "Import playlist").isEnabled)
            assertFalse(text(activity, "Cancel")!!.isEnabled)

            var mainCallbackRan = false
            Handler(Looper.getMainLooper()).post { mainCallbackRan = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("A suspended save must leave Main responsive", mainCallbackRan)

            field(activity, "Local playlist name").setText("Later edit")
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse("The already-started local transaction must finish atomically", activity.isFinishing)

            releaseCommit.countDown()
            await(activity) { activity.isFinishing }

            val saved = catalog.playlists().filterNot { it.id in originalSources }
            assertEquals(listOf("Local draft"), saved.map { it.name })
            assertEquals(listOf("Async station"), catalog.sourceStations(saved.single().id).map { it.title })
        } finally {
            releaseCommit.countDown()
            catalog.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun documentUriRestoresPreviewWithANewViewModelWithoutImporting() {
        val body = playlist("Restored one", "Restored two")
        val selected = fixture("restored.m3u", body)
        val before = repo.playlists().map { it.id }
        val host = launch()
        field(host.get(), "Playlist URL").setText("https://preserved.example/restored.m3u")
        field(host.get(), "Hosted playlist name").setText("Hosted draft")
        selectDocument(host.get(), selected.uri)
        await(host.get()) { title(host.get()) == "Import local playlist" }
        field(host.get(), "Local playlist name").setText("Restored draft")

        val state = Bundle()
        host.saveInstanceState(state)
        assertEquals(selected.uri.toString(), state.getString("phone_import_document_uri"))
        val importKeys = state.keySet().filter { it.startsWith("phone_import_") }
        assertEquals(
            setOf(
                "phone_import_url",
                "phone_import_url_name",
                "phone_import_local_name",
                "phone_import_document_uri"
            ),
            importKeys.toSet()
        )
        importKeys.forEach { key ->
            assertTrue("Only small form strings belong in saved state", state.getString(key)!!.length <= 4096)
            assertFalse("The playlist body must not be saved in a Bundle", state.getString(key) == body)
        }

        host.stop().destroy()
        controllers.remove(host)

        val restored = launch(state)
        val activity = restored.get()
        await(activity) { title(activity) == "Import local playlist" }
        assertNotNull(text(activity, "restored.m3u"))
        assertNotNull(text(activity, "2 stations found"))
        assertEquals("Restored draft", field(activity, "Local playlist name").text.toString())
        assertEquals("Hosted draft", field(activity, "Hosted playlist name").text.toString())
        assertEquals(
            "https://preserved.example/restored.m3u",
            field(activity, "Playlist URL").text.toString()
        )
        assertTrue(button(activity, "Import playlist").isEnabled)
        assertFalse(activity.isFinishing)
        assertEquals(before, repo.playlists().map { it.id })
        assertEquals(0, selected.provider.writeAttempts)
    }

    @Test fun visibleCancelCancelsPreparationAndDiscardsALateFileResult() {
        assertFilePreparationCanBeCancelled(useSystemBack = false)
    }

    @Test fun systemBackCancelsPreparationAndDiscardsALateFileResult() {
        assertFilePreparationCanBeCancelled(useSystemBack = true)
    }

    @Test fun cancellingABlockedReadClosesItsStreamWithoutPublishingAPreview() = runBlocking {
        val input = CloseReleasedInputStream()
        val delivered = AtomicBoolean(false)
        val job = launch(Dispatchers.Default) {
            readPhoneImportPreview(
                readName = {
                    assertTrue(Looper.myLooper() != Looper.getMainLooper())
                    "blocked.m3u"
                },
                openStream = {
                    assertTrue(Looper.myLooper() != Looper.getMainLooper())
                    input
                }
            )
            delivered.set(true)
        }
        try {
            assertTrue("The worker should reach the blocking read", input.entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            assertTrue("Cancellation must close an uninterruptible stream", input.closed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
            assertFalse(delivered.get())
        } finally {
            job.cancel()
            input.close()
            withTimeout(5_000) { job.join() }
        }
    }

    @Test fun cancellingHostedPreparationPreventsALateDownloadFromSaving() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val catalog = StationCatalog(context) {
            started.complete(Unit)
            try {
                // Simulates a transport which finishes after cancellation.
                withContext(NonCancellable) { release.await() }
                playlist("Must not be published")
            } finally {
                completed.complete(Unit)
            }
        }
        additionalCatalogs += catalog
        val before = catalog.playlists().map { it.id }
        val activity = launch().get()
        installCatalog(activity, catalog)
        field(activity, "Playlist URL").setText("https://playlist.example/cancel.m3u")
        button(activity, "Add playlist").performClick()
        await(activity) { started.isCompleted }
        val operation = requireNotNull(activeOperation(activity))
        try {
            assertTrue(text(activity, "Cancel")!!.isEnabled)
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
            assertTrue(operation.isCancelled)
        } finally {
            release.complete(Unit)
            await(activity) { completed.isCompleted && operation.isCompleted }
        }
        assertEquals(before, catalog.playlists().map { it.id })
        assertEquals(before, repo.playlists().map { it.id })
    }

    @Test fun hostedHttpFailureShowsActionableAdviceAndPreservesTheForm() {
        val catalog = StationCatalog(context) {
            throw IOException("HTTP 404")
        }
        additionalCatalogs += catalog
        val before = catalog.playlists().map { it.id }
        val activity = launch().get()
        installCatalog(activity, catalog)
        field(activity, "Playlist URL").setText("https://playlist.example/missing.m3u")
        field(activity, "Hosted playlist name").setText("Keep this draft")
        button(activity, "Add playlist").performClick()

        await(activity) { containsText(activity, "The playlist was not found.") }
        assertTrue(containsText(activity, "Check the URL"))
        assertTrue(containsText(activity, "Your saved playlists are unchanged."))
        assertFalse(containsText(activity, "HTTP 404"))
        assertEquals(
            "https://playlist.example/missing.m3u",
            field(activity, "Playlist URL").text.toString()
        )
        assertEquals("Keep this draft", field(activity, "Hosted playlist name").text.toString())
        assertTrue(button(activity, "Add playlist").isEnabled)
        assertTrue(text(activity, "Cancel")!!.isEnabled)
        assertEquals(before, repo.playlists().map { it.id })
    }

    @Test fun errorsHaveActionableEnglishMessagesWithoutRawProviderDetails() {
        val cases = listOf(
            IOException("HTTP 404") to "Check the URL",
            SafeHttp.HttpStatusException(403) to "Ask the provider",
            IOException("HTTP 429") to "Wait a few minutes",
            IOException("HTTP 503") to "Try again later",
            SocketTimeoutException("raw timeout details") to "Check your internet connection",
            UnknownHostException("private-host.example") to "Check your internet connection",
            ConnectException("raw socket details") to "Check your internet connection",
            IllegalArgumentException("No playable station entries") to "Choose an M3U station playlist",
            IllegalArgumentException("HLS playlists are unsupported") to "Choose an M3U file",
            IllegalArgumentException("M3U file must use valid UTF-8.") to "Save it as a UTF-8 M3U file",
            SecurityException("private document path") to "Choose it again",
            IOException("wrapper", SocketTimeoutException("private timeout")) to "Check your internet connection"
        )
        cases.forEach { (failure, action) ->
            val message = phoneImportErrorMessage(failure)
            assertTrue("Expected actionable advice for ${failure.javaClass.simpleName}: $message",
                message.contains(action))
            assertTrue(message.endsWith("Your saved playlists are unchanged."))
            assertFalse(message.contains("HTTP "))
            assertFalse(message.contains("private-host.example"))
            assertFalse(message.contains("raw "))
            assertFalse(message.contains("private document path"))
        }

        val unknown = phoneImportErrorMessage(IOException("https://private.example/?token=synthetic"))
        assertTrue(unknown.contains("Check the source and try again."))
        assertFalse(unknown.contains("private.example"))
        assertFalse(unknown.contains("token"))
    }

    @Test fun visibleFormCaptionsLabelDistinctEditableFields() {
        val activity = launch().get()
        val fields = listOf(
            field(activity, "Playlist URL"),
            field(activity, "Hosted playlist name"),
            field(activity, "Local playlist name")
        )
        assertTrue("Every editable field needs a generated ID", fields.all { it.id != View.NO_ID })
        assertEquals("Field IDs must be unique", fields.size, fields.map { it.id }.toSet().size)
        assertFieldCaption(activity, "Playlist URL", "Playlist URL")
        assertFieldCaption(activity, "Hosted playlist name", "Name (optional)")

        selectDocument(activity, fixture("labels.m3u", playlist("One")).uri)
        await(activity) { title(activity) == "Import local playlist" }
        assertFieldCaption(activity, "Local playlist name", "Name (optional)")
    }

    @Test fun statusMessagesArePoliteLiveRegionsAndSharedHeadingsHaveHeadingSemantics() {
        val activity = launch().get()
        button(activity, "Add playlist").performClick()
        assertEquals(
            View.ACCESSIBILITY_LIVE_REGION_POLITE,
            text(activity, "Enter a playlist URL first.")!!.accessibilityLiveRegion
        )
        assertTrue(ViewCompat.isAccessibilityHeading(PhoneUi.heading(activity, "Settings")))
        assertImportHeaderAccessibility(activity, "Add playlist")

        selectDocument(activity, fixture("accessible.m3u", playlist("One")).uri)
        await(activity) { title(activity) == "Import local playlist" }
        assertEquals(
            View.ACCESSIBILITY_LIVE_REGION_POLITE,
            text(activity, "1 stations found")!!.accessibilityLiveRegion
        )
        assertImportHeaderAccessibility(activity, "Import local playlist")
    }

    private fun assertFieldCaption(
        activity: PhoneImportActivity,
        description: String,
        expectedCaption: String
    ) {
        val editText = field(activity, description)
        assertTrue(editText.id != View.NO_ID)
        val caption = views(activity).filterIsInstance<TextView>().single {
            it !is EditText && it.labelFor == editText.id
        }
        assertEquals(expectedCaption, caption.text.toString())
        assertEquals(editText.id, caption.labelFor)
        assertTrue("The caption must label the field in its own form", caption.parent === editText.parent)
        assertEquals(View.VISIBLE, caption.visibility)
        assertEquals(View.VISIBLE, (caption.parent as View).visibility)
    }

    private fun assertImportHeaderAccessibility(
        activity: PhoneImportActivity,
        expectedTitle: String
    ) {
        val headerTitle = views(activity).filterIsInstance<TextView>().single {
            it !is Button && it.text.toString() == expectedTitle
        }
        assertTrue(ViewCompat.isAccessibilityHeading(headerTitle))
        val titleInfo = headerTitle.createAccessibilityNodeInfo()
        try {
            assertTrue("The actual import title must be exposed as a heading", titleInfo.isHeading)
        } finally {
            titleInfo.recycle()
        }

        val header = headerTitle.parent as ViewGroup
        val cancel = (0 until header.childCount).map { header.getChildAt(it) }
            .filterIsInstance<TextView>().single { it.text.toString() == "Cancel" }
        val cancelInfo = cancel.createAccessibilityNodeInfo()
        try {
            assertEquals(Button::class.java.name, cancelInfo.className.toString())
            assertEquals("Cancel", cancelInfo.text.toString())
            assertTrue(cancelInfo.isClickable)
            assertTrue(cancelInfo.isEnabled)
        } finally {
            cancelInfo.recycle()
        }
    }

    private fun assertFilePreparationCanBeCancelled(useSystemBack: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val before = repo.playlists().map { it.id }
        val selected = fixture("late.m3u", playlist("Late station")) {
            entered.countDown()
            var released = false
            while (!released) {
                try {
                    released = release.await(5, TimeUnit.SECONDS)
                    check(released) { "Test did not release the document provider" }
                } catch (_: InterruptedException) {
                    // Deliberately model a provider which returns after cancellation.
                }
            }
        }
        val activity = launch().get()
        selectDocument(activity, selected.uri)
        val operation = requireNotNull(activeOperation(activity))
        try {
            assertTrue("The worker should open the selected document", entered.await(5, TimeUnit.SECONDS))
            assertTrue(text(activity, "Cancel")!!.isEnabled)
            if (useSystemBack) {
                activity.onBackPressedDispatcher.onBackPressed()
            } else {
                text(activity, "Cancel")!!.performClick()
            }
            assertTrue(activity.isFinishing)
            assertTrue(operation.isCancelled)
        } finally {
            release.countDown()
            await(activity) { operation.isCompleted }
        }
        assertEquals("Add playlist", title(activity))
        assertTrue(text(activity, "Late station") == null)
        assertEquals(before, repo.playlists().map { it.id })
        assertEquals(0, selected.provider.writeAttempts)
    }

    private fun installCatalog(activity: PhoneImportActivity, catalog: StationCatalog) {
        PhonePlaybackActivity::class.java.getDeclaredField("repo").apply {
            isAccessible = true
            set(activity, catalog)
        }
    }

    private fun activeOperation(activity: PhoneImportActivity): Job? =
        PhoneImportActivity::class.java.getDeclaredField("activeOperation").let {
            it.isAccessible = true
            it.get(activity) as Job?
        }

    private fun launch(
        savedState: Bundle? = null
    ): org.robolectric.android.controller.ActivityController<PhoneImportActivity> {
        shadowOf(context.applicationContext as Application)
            .declareComponentUnbindable(ComponentName(context, StreamingRadioService::class.java))
        val host = Robolectric.buildActivity(PhoneImportActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        controllers += host
        host.create(savedState).start()
        return host
    }

    private fun selectDocument(activity: PhoneImportActivity, uri: Uri) {
        val caption = if (title(activity) == "Import local playlist") "Choose another file" else "Choose M3U file"
        button(activity, caption).performClick()
        val launched = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("OpenDocument should launch the native file picker", launched)
        val result = android.content.Intent().setData(uri)
        assertTrue(activity.activityResultRegistry.dispatchResult(
            launched.requestCode, Activity.RESULT_OK, result))
    }

    private fun fixture(
        name: String,
        content: String,
        beforeOpen: (() -> Unit)? = null
    ): Fixture {
        val file = File.createTempFile("phone-import-", ".m3u", context.cacheDir)
        file.writeText(content, Charsets.UTF_8)
        temporaryFiles += file
        val authority = "phone.import.test.${UUID.randomUUID()}"
        val provider = ReadOnlyPlaylistProvider(file, name, beforeOpen)
        val providerInfo = android.content.pm.ProviderInfo().apply {
            this.authority = authority
            applicationInfo = context.applicationInfo
        }
        ContentProviderController.of(provider).create(providerInfo)
        val uri = Uri.parse("content://$authority/${UUID.randomUUID()}.m3u")
        return Fixture(uri, file, provider)
    }

    private fun await(activity: PhoneImportActivity, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val status = views(activity).filterIsInstance<TextView>().map { it.text.toString() }
            .filter { it.isNotBlank() }.joinToString(" | ")
        assertTrue("Timed out waiting for the import flow; title=${title(activity)}; text=$status", condition())
    }

    private fun title(activity: PhoneImportActivity) = text(activity, "Import local playlist")?.text?.toString()
        ?: text(activity, "Add playlist")?.text?.toString()

    private fun field(activity: PhoneImportActivity, description: String) =
        views(activity).filterIsInstance<EditText>().first { it.contentDescription == description }

    private fun button(activity: PhoneImportActivity, vararg captions: String): Button =
        views(activity).filterIsInstance<Button>().first { it.text.toString() in captions }

    private fun text(activity: PhoneImportActivity, value: String): TextView? =
        views(activity).filterIsInstance<TextView>().firstOrNull { it.text.toString() == value }

    private fun containsText(activity: PhoneImportActivity, value: String): Boolean =
        views(activity).filterIsInstance<TextView>().any { it.text.toString().contains(value) }

    private fun views(activity: Activity): List<View> {
        fun collect(view: View): List<View> = listOf(view) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { collect(view.getChildAt(it)) }
            else emptyList()
        return collect(activity.findViewById(android.R.id.content))
    }

    private fun playlist(vararg names: String) = buildString {
        append("#EXTM3U\n")
        names.forEachIndexed { index, name ->
            append("#EXTINF:-1,").append(name).append('\n')
            append("https://radio.example/").append(index).append('\n')
        }
    }

    private data class Fixture(val uri: Uri, val file: File, val provider: ReadOnlyPlaylistProvider)

    private class CloseReleasedInputStream : InputStream() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        private val isClosed = AtomicBoolean(false)

        override fun read(): Int {
            entered.countDown()
            while (!isClosed.get()) {
                try {
                    closed.await()
                } catch (_: InterruptedException) {
                    // Cancellation must close the stream even if reads ignore interruption.
                }
            }
            throw IOException("Synthetic stream closed")
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            if (length == 0) 0 else read()

        override fun close() {
            isClosed.set(true)
            closed.countDown()
        }
    }

    private class ReadOnlyPlaylistProvider(
        private val file: File,
        private val name: String,
        private val beforeOpen: (() -> Unit)? = null
    ) : ContentProvider() {
        var writeAttempts = 0

        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/x-mpegurl"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(name)) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode != "r") writeAttempts++
            check(mode == "r") { "M3U provider is read-only" }
            beforeOpen?.invoke()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? { writeAttempts++; return null }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            writeAttempts++; return 0
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
            selectionArgs: Array<out String>?): Int { writeAttempts++; return 0 }
    }
}
