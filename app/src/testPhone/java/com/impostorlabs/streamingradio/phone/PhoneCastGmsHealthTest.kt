package com.impostorlabs.streamingradio.phone

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Process
import android.widget.Button
import android.widget.TextView
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.playback.ConnectionPhase
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneCastGmsHealthTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        PhoneCastGmsHealth.resetForTest(app)
        PhoneDiagnosticLog.clearForTest()
        PhoneProcessRestartActivity.pidKiller = {}
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @After
    fun tearDown() {
        PhoneCastGmsHealth.resetForTest(app)
        PhoneProcessRestartActivity.pidKiller = { Process.killProcess(it) }
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @Test
    fun gmsUpdateWithModifiedDynamiteSplitIsDetectedAsStaleWhileNoGmsStaysUnavailable() {
        // Device without Play Services must return Unavailable, never Stale.
        PhoneCastGmsHealth.gmsFingerprintProvider = { null }
        PhoneCastGmsHealth.dynamiteProbe = { Result.failure(RuntimeException("No GMS installed")) }
        PhoneCastGmsHealth.setBaselineFingerprintForTest(null)
        assertEquals(PhoneCastGmsHealth.ProbeResult.Unavailable, PhoneCastGmsHealth.checkHealth(app))

        // Device that booted on GMS 26.50.31 and silently updated on disk to 26.50.32.
        PhoneCastGmsHealth.resetForTest(app)
        val oldGms = PhoneCastGmsHealth.GmsFingerprint(
            versionCode = 265031035L,
            lastUpdateTime = 1_700_000_000_000L,
            sourceDir = "/data/app/old/base.apk",
            splitDirsDigest = "/data/app/old/split_DynamiteModulesC_installtime.apk"
        )
        val newGms = PhoneCastGmsHealth.GmsFingerprint(
            versionCode = 265032001L,
            lastUpdateTime = 1_700_000_060_000L,
            sourceDir = "/data/app/new/base.apk",
            splitDirsDigest = "/data/app/new/split_DynamiteModulesC_installtime.apk"
        )
        PhoneCastGmsHealth.setBaselineFingerprintForTest(oldGms)
        PhoneCastGmsHealth.gmsFingerprintProvider = { newGms }
        PhoneCastGmsHealth.dynamiteProbe = {
            Result.failure(
                RuntimeException("Module APK has been modified: FileBasedSplitApk(DynamiteModulesC_installtime)")
            )
        }

        val first = PhoneCastGmsHealth.checkHealth(app)
        assertTrue("Expected Stale probe result, got $first", first is PhoneCastGmsHealth.ProbeResult.Stale)
        assertTrue((first as PhoneCastGmsHealth.ProbeResult.Stale).reason.contains("265031035->265032001"))

        // Once poisoned in-process, Stale stays latched even if probe is not re-invoked.
        var probeCalls = 0
        PhoneCastGmsHealth.dynamiteProbe = {
            probeCalls += 1
            Result.success(Unit)
        }
        val second = PhoneCastGmsHealth.checkHealth(app)
        assertTrue(second is PhoneCastGmsHealth.ProbeResult.Stale)
        assertEquals(0, probeCalls)
    }

    @Test
    fun idleBackgroundProcessExitsSilentlyOnGmsPackageReplacedAndPreservesActivePlaybackOrAndroidAuto() {
        var killCount = 0
        var idle = false
        PhoneCastGmsHealth.processKiller = { killCount += 1 }
        PhoneCastGmsHealth.isIdleProvider = { idle }

        // Active playback / Android Auto -> must NOT kill process when GMS updates.
        PhoneCastGmsHealth.setStartedActivityCountForTest(0)
        PhoneCastGmsHealth.onGmsPackageReplaced(app)
        assertEquals(0, killCount)

        // Foreground activity visible -> must NOT kill process even when playback is idle.
        idle = true
        PhoneCastGmsHealth.setStartedActivityCountForTest(1)
        PhoneCastGmsHealth.onGmsPackageReplaced(app)
        assertEquals(0, killCount)

        // Completely idle in background -> silently self-exits so next launch loads fresh GMS.
        PhoneCastGmsHealth.setStartedActivityCountForTest(0)
        assertTrue(PhoneCastGmsHealth.maybeExitIdleProcess(app, trigger = "activityStopped"))
        assertEquals(1, killCount)
    }

    @Test
    fun foregroundResumeOnStaleIdleProcessLaunchesRestartTrampolineOnceWithCooldown() {
        var clock = 100_000L
        var launches = 0
        var launchedIntent: Intent? = null
        val oldGms = PhoneCastGmsHealth.GmsFingerprint(265031035L, 1L, "/old", "split1")
        val newGms = PhoneCastGmsHealth.GmsFingerprint(265032001L, 2L, "/new", "split2")

        PhoneCastGmsHealth.nowWallMs = { clock }
        PhoneCastGmsHealth.setBaselineFingerprintForTest(oldGms)
        PhoneCastGmsHealth.gmsFingerprintProvider = { newGms }
        PhoneCastGmsHealth.dynamiteProbe = {
            Result.failure(RuntimeException("Failed to get module context"))
        }
        PhoneCastGmsHealth.isIdleProvider = { true }
        PhoneCastGmsHealth.restartLauncher = { _, nextIntent ->
            launches += 1
            launchedIntent = nextIntent
            true
        }

        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        assertTrue(PhoneCastGmsHealth.maybeRestartIdleOnForeground(activity))
        assertEquals(1, launches)
        assertEquals(PhoneLibraryActivity::class.java.name, launchedIntent?.component?.className)

        // Simulate a fresh process booting 10 seconds later while GMS still fails -> cooldown blocks loop.
        PhoneCastGmsHealth.resetForTest(context = null)
        clock += 10_000L
        PhoneCastGmsHealth.nowWallMs = { clock }
        PhoneCastGmsHealth.setBaselineFingerprintForTest(oldGms)
        PhoneCastGmsHealth.gmsFingerprintProvider = { newGms }
        PhoneCastGmsHealth.dynamiteProbe = {
            Result.failure(RuntimeException("Failed to get module context"))
        }
        PhoneCastGmsHealth.isIdleProvider = { true }
        PhoneCastGmsHealth.restartLauncher = { _, _ ->
            launches += 1
            true
        }
        assertFalse(PhoneCastGmsHealth.maybeRestartIdleOnForeground(activity))
        assertEquals(1, launches)

        // After the 60s cooldown window elapses, auto-restart is permitted again.
        clock += PhoneCastGmsHealth.RESTART_COOLDOWN_MS
        assertTrue(PhoneCastGmsHealth.maybeRestartIdleOnForeground(activity))
        assertEquals(2, launches)
    }

    @Test
    fun staleCastTapPersistsPendingSpeakerAndLaunchesRestartWithoutRetryingAndFallsBackUnderCooldown() {
        var clock = 500_000L
        var restartLaunches = 0
        var selectRouteCalls = 0
        val oldGms = PhoneCastGmsHealth.GmsFingerprint(265031035L, 1L, "/old", "split1")
        val newGms = PhoneCastGmsHealth.GmsFingerprint(265032001L, 2L, "/new", "split2")

        PhoneCastGmsHealth.nowWallMs = { clock }
        PhoneCastGmsHealth.setBaselineFingerprintForTest(oldGms)
        PhoneCastGmsHealth.gmsFingerprintProvider = { newGms }
        PhoneCastGmsHealth.dynamiteProbe = {
            Result.failure(
                RuntimeException("Module APK has been modified: FileBasedSplitApk(DynamiteModulesC_installtime)")
            )
        }
        PhoneCastGmsHealth.restartLauncher = { _, _ ->
            restartLaunches += 1
            true
        }

        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(channelId = "station_nova"))
        LivePlaybackHub.dispatch(
            PlaybackSignal.TransportUpdated(
                requested = true,
                audible = true,
                phase = ConnectionPhase.LIVE
            )
        )

        val activityController = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activityController.create().start().resume().visible()

        val groupId = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:b9517824-46e6-4c6d-9c0e-4ce4460bcbf6"
        val idleRoutes = listOf(
            PhoneCastSpeakerState.AvailableSpeaker(
                id = groupId,
                name = "- Family Room Speakers",
                kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                canAddToGroup = false,
                subtitle = "YouTube Music"
            )
        )

        val dialog = PhoneCastChooserDialog(activity).apply {
            routesOverrideForTest = { idleRoutes }
            selectRouteHandlerForTest = {
                selectRouteCalls += 1
                true
            }
        }
        dialog.show()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val row = dialog.window?.decorView?.findViewWithTag<android.view.View>(
            "cast_chooser_item_${PhoneCastSpeakerState.canonicalKey(groupId)}"
        )
        assertNotNull("Expected idle group row", row)
        row!!.performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        // Must NOT call selectRoute or spin on doomed retries; must launch restart and persist target.
        assertEquals(0, selectRouteCalls)
        assertEquals(1, restartLaunches)
        val pending = PhoneCastGmsHealth.consumePendingCastRequest(app)
        assertNotNull(pending)
        assertEquals(groupId, pending!!.routeId)
        assertEquals("- Family Room Speakers", pending.routeName)
        assertEquals("station_nova", pending.stationId)
        assertTrue(pending.wasPlaying)
        // Atomic consume: second read returns null.
        assertNull(PhoneCastGmsHealth.consumePendingCastRequest(app))

        // Simulate tapping again within 60s cooldown (fresh process still broken):
        // must fail fast into the existing notice banner without restarting or calling selectRoute.
        PhoneCastGmsHealth.resetForTest(context = null)
        clock += 5_000L
        PhoneCastGmsHealth.nowWallMs = { clock }
        PhoneCastGmsHealth.setBaselineFingerprintForTest(oldGms)
        PhoneCastGmsHealth.gmsFingerprintProvider = { newGms }
        PhoneCastGmsHealth.dynamiteProbe = {
            Result.failure(RuntimeException("Failed to get module context"))
        }
        PhoneCastGmsHealth.restartLauncher = { _, _ ->
            restartLaunches += 1
            true
        }

        val secondDialog = PhoneCastChooserDialog(activity).apply {
            routesOverrideForTest = { idleRoutes }
            selectRouteHandlerForTest = {
                selectRouteCalls += 1
                true
            }
        }
        secondDialog.show()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val secondRow = secondDialog.window?.decorView?.findViewWithTag<android.view.View>(
            "cast_chooser_item_${PhoneCastSpeakerState.canonicalKey(groupId)}"
        )
        assertNotNull(secondRow)
        secondRow!!.performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(0, selectRouteCalls)
        assertEquals(1, restartLaunches)
        val expectedNotice = activity.getString(R.string.cast_chooser_err_gms_updated)
        val allText = collectAllText(secondDialog.window?.decorView)
        assertTrue("Expected GMS restart notice in dialog text, got: $allText", allText.contains(expectedNotice))
        secondDialog.dismissExplicitly()
        activityController.pause().stop().destroy()
    }

    @Test
    fun restartTrampolineKillsOldMainPidAndRelaunchesValidSamePackageIntentOnly() {
        val killedPids = mutableListOf<Int>()
        PhoneProcessRestartActivity.pidKiller = { killedPids.add(it) }

        val target = Intent(app, PhoneLibraryActivity::class.java)
        val validLaunch = Intent(app, PhoneProcessRestartActivity::class.java).apply {
            putExtra(PhoneProcessRestartActivity.EXTRA_NEXT_INTENT, target)
            putExtra(PhoneProcessRestartActivity.EXTRA_MAIN_PID, 99999)
        }
        val controller = Robolectric.buildActivity(PhoneProcessRestartActivity::class.java, validLaunch).create()
        val activity = controller.get()

        assertTrue("Expected old main PID to be killed", killedPids.contains(99999))
        assertTrue(activity.isFinishing)
        val started = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(PhoneLibraryActivity::class.java.name, started.component?.className)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0)

        // Cross-package forged target must be rejected without launching.
        killedPids.clear()
        val foreignTarget = Intent().apply {
            component = ComponentName("com.evil.example", "com.evil.example.FakeActivity")
        }
        val forgedLaunch = Intent(app, PhoneProcessRestartActivity::class.java).apply {
            putExtra(PhoneProcessRestartActivity.EXTRA_NEXT_INTENT, foreignTarget)
            putExtra(PhoneProcessRestartActivity.EXTRA_MAIN_PID, 88888)
        }
        val forgedActivity = Robolectric.buildActivity(PhoneProcessRestartActivity::class.java, forgedLaunch).create().get()
        assertFalse(killedPids.contains(88888))
        assertTrue(forgedActivity.isFinishing)
        assertNull(Shadows.shadowOf(forgedActivity).nextStartedActivity)
    }

    private fun collectAllText(view: android.view.View?): String {
        if (view == null) return ""
        val sb = StringBuilder()
        if (view is TextView && view !is Button && view.visibility == android.view.View.VISIBLE) {
            sb.appendLine(view.text)
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                sb.append(collectAllText(view.getChildAt(i)))
            }
        }
        return sb.toString()
    }
}
