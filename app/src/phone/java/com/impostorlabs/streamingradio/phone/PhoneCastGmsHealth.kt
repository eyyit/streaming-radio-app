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

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.google.android.gms.dynamite.DynamiteModule
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.StreamingRadioService

/**
 * Detects Google Play services Cast Dynamite drift after silent GMS updates while this app
 * process stays alive (`FileBasedSplitApk(DynamiteModulesC_installtime)` modified), recycles
 * idle processes quietly, and coordinates a bounded `:restart` trampoline + post-restart Cast
 * handoff when the user taps Cast during active listening.
 */
internal object PhoneCastGmsHealth {
    const val GMS_PACKAGE_NAME = "com.google.android.gms"
    const val CAST_DYNAMITE_MODULE_ID = "com.google.android.gms.cast.framework.dynamite"

    private const val PREFS_NAME = "phone_cast_gms_health"
    private const val KEY_LAST_RESTART_WALL_MS = "last_restart_wall_ms"
    private const val KEY_PENDING_ROUTE_ID = "pending_route_id"
    private const val KEY_PENDING_CANONICAL_KEY = "pending_canonical_key"
    private const val KEY_PENDING_ROUTE_NAME = "pending_route_name"
    private const val KEY_PENDING_STATION_ID = "pending_station_id"
    private const val KEY_PENDING_WAS_PLAYING = "pending_was_playing"
    private const val KEY_PENDING_EXPIRES_WALL_MS = "pending_expires_wall_ms"

    internal const val RESTART_COOLDOWN_MS = 60_000L
    internal const val PENDING_CAST_TTL_MS = 20_000L

    internal data class GmsFingerprint(
        val versionCode: Long,
        val lastUpdateTime: Long,
        val sourceDir: String?,
        val splitDirsDigest: String?
    )

    internal sealed class ProbeResult {
        data object Healthy : ProbeResult()
        data object Unavailable : ProbeResult()
        data class Stale(val reason: String) : ProbeResult()
    }

    internal data class PendingPostRestartCast(
        val routeId: String,
        val canonicalKey: String,
        val routeName: String,
        val stationId: String?,
        val wasPlaying: Boolean,
        val expiresAtWallMs: Long
    )

    @Volatile
    private var initialized = false

    @Volatile
    private var baselineFingerprint: GmsFingerprint? = null

    @Volatile
    private var castContextInitialized = false

    @Volatile
    private var gmsPackageReplaced = false

    @Volatile
    private var staleLatchedReason: String? = null

    @Volatile
    private var startedActivityCount = 0

    @Volatile
    private var restartInFlight = false

    private var registeredApp: Application? = null
    private var packageReceiver: BroadcastReceiver? = null
    private var activityCallbacks: Application.ActivityLifecycleCallbacks? = null

    @VisibleForTesting
    internal var gmsFingerprintProvider: (Context) -> GmsFingerprint? = ::defaultReadGmsFingerprint

    @VisibleForTesting
    internal var dynamiteProbe: (Context) -> Result<Unit> = ::defaultProbeDynamite

    @VisibleForTesting
    internal var nowWallMs: () -> Long = { System.currentTimeMillis() }

    @VisibleForTesting
    internal var isIdleProvider: (Context) -> Boolean = ::defaultIsAppIdle

    @VisibleForTesting
    internal var processKiller: () -> Unit = { Process.killProcess(Process.myPid()) }

    @VisibleForTesting
    internal var restartLauncher: (Activity, Intent) -> Boolean = { activity, nextIntent ->
        PhoneProcessRestartActivity.launch(activity, nextIntent)
    }

    @Synchronized
    fun initialize(application: Application) {
        if (initialized) return
        initialized = true
        val appContext = application.applicationContext
        baselineFingerprint = runCatching { gmsFingerprintProvider(appContext) }.getOrNull()
        registeredApp = application

        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (activity is PhoneProcessRestartActivity) return
                startedActivityCount += 1
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (activity is PhoneProcessRestartActivity) return
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0 && (gmsPackageReplaced || staleLatchedReason != null)) {
                    maybeExitIdleProcess(appContext, trigger = "activityStopped")
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        activityCallbacks = callbacks
        application.registerActivityLifecycleCallbacks(callbacks)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action != Intent.ACTION_PACKAGE_REPLACED) return
                val pkg = intent.data?.schemeSpecificPart
                if (pkg != GMS_PACKAGE_NAME) return
                onGmsPackageReplaced(context.applicationContext)
            }
        }
        packageReceiver = receiver
        val filter = IntentFilter(Intent.ACTION_PACKAGE_REPLACED).apply {
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    fun markCastContextInitialized() {
        castContextInitialized = true
    }

    internal fun onGmsPackageReplaced(appContext: Context) {
        gmsPackageReplaced = true
        val current = runCatching { gmsFingerprintProvider(appContext) }.getOrNull()
        PhoneDiagnosticLog.record(
            "CastGms",
            "gmsPackageReplaced baseline=${baselineFingerprint?.versionCode} current=${current?.versionCode}"
        )
        maybeExitIdleProcess(appContext, trigger = "packageReplaced")
    }

    internal fun hasGmsVersionDrifted(context: Context): Boolean {
        val base = baselineFingerprint ?: return gmsPackageReplaced
        val current = runCatching { gmsFingerprintProvider(context.applicationContext) }.getOrNull()
        return gmsPackageReplaced || (current != null && current != base)
    }

    /**
     * Checks whether the GMS Cast Dynamite module in this process has become stale due to an
     * in-place Play services update. Safe to call on devices without Play services.
     */
    internal fun checkHealth(context: Context): ProbeResult {
        staleLatchedReason?.let { return ProbeResult.Stale(it) }
        val appContext = context.applicationContext
        val base = baselineFingerprint
        val current = runCatching { gmsFingerprintProvider(appContext) }.getOrNull()
        val drifted = gmsPackageReplaced || (base != null && current != null && current != base)

        if (base == null && current == null && !castContextInitialized && !gmsPackageReplaced) {
            return ProbeResult.Unavailable
        }

        val probe = runCatching { dynamiteProbe(appContext) }
            .getOrElse { Result.failure(it) }
        if (probe.isSuccess) {
            castContextInitialized = true
            return ProbeResult.Healthy
        }

        val err = probe.exceptionOrNull()
        val msg = err?.message.orEmpty()
        val explicitModified = msg.contains("modified", ignoreCase = true) ||
            msg.contains("out of date", ignoreCase = true) ||
            msg.contains("module context", ignoreCase = true)

        if (drifted || castContextInitialized || explicitModified) {
            val reason = buildString {
                if (drifted) {
                    append("gmsDrift:")
                    append(base?.versionCode ?: -1)
                    append("->")
                    append(current?.versionCode ?: -1)
                } else {
                    append("dynamiteLoadFailed")
                }
                if (msg.isNotBlank()) {
                    append('(')
                    append(msg.take(80))
                    append(')')
                }
            }
            staleLatchedReason = reason
            PhoneDiagnosticLog.record("CastGms", "staleDetected reason=$reason")
            return ProbeResult.Stale(reason)
        }
        return ProbeResult.Unavailable
    }

    internal fun maybeExitIdleProcess(context: Context, trigger: String): Boolean {
        val appContext = context.applicationContext
        if (restartInFlight) return false
        if (startedActivityCount > 0) return false
        if (!isIdleProvider(appContext)) return false
        val shouldExit = gmsPackageReplaced || staleLatchedReason != null || hasGmsVersionDrifted(appContext)
        if (!shouldExit) return false
        PhoneDiagnosticLog.record("CastGms", "idleSelfExit trigger=$trigger")
        processKiller()
        return true
    }

    /**
     * Called when a phone activity enters `onStart`. If Play services updated while the process
     * sat cached/frozen and playback/Cast/Android Auto are completely idle, transparently hop
     * through `:restart` into a fresh process before the user ever taps Cast.
     */
    internal fun maybeRestartIdleOnForeground(activity: Activity): Boolean {
        if (restartInFlight || activity is PhoneProcessRestartActivity) return false
        val appContext = activity.applicationContext
        if (!hasGmsVersionDrifted(appContext) && staleLatchedReason == null) return false
        if (!isIdleProvider(appContext)) return false
        val health = checkHealth(appContext)
        if (health !is ProbeResult.Stale) return false
        if (!canAutoRestart(appContext)) {
            PhoneDiagnosticLog.record("CastGms", "foregroundRestartSkipped reason=cooldown")
            return false
        }
        return triggerRestart(
            activity = activity,
            nextIntent = buildRelaunchIntent(activity),
            pendingCast = null,
            trigger = "foregroundIdle"
        )
    }

    /**
     * Attempts seamless restart + post-restart Cast connect when the user taps a Cast route and
     * Cast Dynamite is poisoned. Returns `true` if a restart trampoline was launched (caller
     * should abort the doomed connect attempt), or `false` if cooldown/missing activity prevents
     * auto-restart (caller should show a clear restart notice without retrying).
     */
    internal fun tryRecoverStaleCastTap(
        context: Context,
        routeId: String,
        routeName: String,
        stationId: String?,
        wasPlaying: Boolean,
        beforeRestart: () -> Unit = {}
    ): Boolean {
        if (restartInFlight) return true
        val appContext = context.applicationContext
        val activity = findActivity(context)
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            PhoneDiagnosticLog.record("CastGms", "castTapRestartSkipped reason=noActivity")
            return false
        }
        if (!canAutoRestart(appContext)) {
            PhoneDiagnosticLog.record("CastGms", "castTapRestartSkipped reason=cooldown")
            return false
        }
        val pending = PendingPostRestartCast(
            routeId = routeId,
            canonicalKey = PhoneCastSpeakerState.canonicalKey(routeId),
            routeName = routeName,
            stationId = stationId?.takeIf { it.isNotBlank() },
            wasPlaying = wasPlaying,
            expiresAtWallMs = nowWallMs() + PENDING_CAST_TTL_MS
        )
        runCatching { beforeRestart() }
        return triggerRestart(
            activity = activity,
            nextIntent = buildRelaunchIntent(activity),
            pendingCast = pending,
            trigger = "castTap"
        )
    }

    private fun triggerRestart(
        activity: Activity,
        nextIntent: Intent,
        pendingCast: PendingPostRestartCast?,
        trigger: String
    ): Boolean {
        val appContext = activity.applicationContext
        val now = nowWallMs()
        val prefs = healthPrefs(appContext)
        val editor = prefs.edit().putLong(KEY_LAST_RESTART_WALL_MS, now)
        if (pendingCast != null) {
            editor
                .putString(KEY_PENDING_ROUTE_ID, pendingCast.routeId)
                .putString(KEY_PENDING_CANONICAL_KEY, pendingCast.canonicalKey)
                .putString(KEY_PENDING_ROUTE_NAME, pendingCast.routeName)
                .putString(KEY_PENDING_STATION_ID, pendingCast.stationId)
                .putBoolean(KEY_PENDING_WAS_PLAYING, pendingCast.wasPlaying)
                .putLong(KEY_PENDING_EXPIRES_WALL_MS, pendingCast.expiresAtWallMs)
        } else {
            clearPendingFields(editor)
        }
        // Flush synchronously before the trampoline kills this process.
        editor.commit()

        PhoneDiagnosticLog.record(
            "CastGms",
            "launchRestart trigger=$trigger route=${PhoneDiagnosticLog.redactIdentity(pendingCast?.routeId)} wasPlaying=${pendingCast?.wasPlaying}"
        )
        restartInFlight = true
        val launched = runCatching { restartLauncher(activity, nextIntent) }.getOrDefault(false)
        if (!launched) {
            restartInFlight = false
            clearPendingCast(appContext)
            PhoneDiagnosticLog.record("CastGms", "launchRestartFailed trigger=$trigger")
        }
        return launched
    }

    internal fun canAutoRestart(context: Context): Boolean {
        val last = healthPrefs(context.applicationContext).getLong(KEY_LAST_RESTART_WALL_MS, 0L)
        if (last <= 0L) return true
        val elapsed = nowWallMs() - last
        return elapsed < 0L || elapsed >= RESTART_COOLDOWN_MS
    }

    internal fun consumePendingCastRequest(context: Context): PendingPostRestartCast? {
        val prefs = healthPrefs(context.applicationContext)
        val routeId = prefs.getString(KEY_PENDING_ROUTE_ID, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val routeName = prefs.getString(KEY_PENDING_ROUTE_NAME, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val canonicalKey = prefs.getString(KEY_PENDING_CANONICAL_KEY, null).orEmpty()
        val stationId = prefs.getString(KEY_PENDING_STATION_ID, null)?.takeIf { it.isNotBlank() }
        val wasPlaying = prefs.getBoolean(KEY_PENDING_WAS_PLAYING, false)
        val expiresAt = prefs.getLong(KEY_PENDING_EXPIRES_WALL_MS, 0L)
        clearPendingCast(context)
        val now = nowWallMs()
        if (expiresAt <= 0L || now > expiresAt) {
            PhoneDiagnosticLog.record("CastGms", "discardedExpiredPendingCast")
            return null
        }
        return PendingPostRestartCast(
            routeId = routeId,
            canonicalKey = canonicalKey,
            routeName = routeName,
            stationId = stationId,
            wasPlaying = wasPlaying,
            expiresAtWallMs = expiresAt
        )
    }

    internal fun clearPendingCast(context: Context) {
        healthPrefs(context.applicationContext).edit().also(::clearPendingFields).apply()
    }

    internal fun diagnosticSummary(context: Context): String {
        val base = baselineFingerprint?.versionCode
        val current = runCatching { gmsFingerprintProvider(context.applicationContext) }.getOrNull()?.versionCode
        val stale = staleLatchedReason ?: "none"
        return "GmsCastHealth: baseline=$base current=$current replaced=$gmsPackageReplaced stale=$stale"
    }

    private fun clearPendingFields(editor: SharedPreferences.Editor) {
        editor
            .remove(KEY_PENDING_ROUTE_ID)
            .remove(KEY_PENDING_CANONICAL_KEY)
            .remove(KEY_PENDING_ROUTE_NAME)
            .remove(KEY_PENDING_STATION_ID)
            .remove(KEY_PENDING_WAS_PLAYING)
            .remove(KEY_PENDING_EXPIRES_WALL_MS)
    }

    private fun healthPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun buildRelaunchIntent(activity: Activity): Intent {
        val targetClass = when (activity) {
            is PhonePlayerActivity -> PhonePlayerActivity::class.java
            else -> PhoneLibraryActivity::class.java
        }
        return Intent(activity.applicationContext, targetClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
    }

    internal fun findActivity(context: Context?): Activity? {
        var current = context
        var hops = 0
        while (current != null && hops < 12) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
            hops += 1
        }
        return null
    }

    private fun defaultReadGmsFingerprint(context: Context): GmsFingerprint? = runCatching {
        val info: PackageInfo = context.packageManager.getPackageInfo(GMS_PACKAGE_NAME, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val appInfo = info.applicationInfo
        val splits = appInfo?.splitSourceDirs?.sorted()?.joinToString("|")
        GmsFingerprint(
            versionCode = versionCode,
            lastUpdateTime = info.lastUpdateTime,
            sourceDir = appInfo?.sourceDir,
            splitDirsDigest = splits
        )
    }.getOrNull()

    private fun defaultProbeDynamite(context: Context): Result<Unit> = runCatching {
        DynamiteModule.load(
            context.applicationContext,
            DynamiteModule.PREFER_REMOTE,
            CAST_DYNAMITE_MODULE_ID
        )
        Unit
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun defaultIsAppIdle(context: Context): Boolean {
        if (StreamingRadioService.hasActiveAndroidAutoSession) return false
        val hub = LivePlaybackHub.snapshot()
        if (hub.playbackRequested || hub.audioAudible) return false
        if (PhoneCastPlaybackService.isForegroundActive) return false
        val routing = PhoneCastRouting.currentOrNull()
        if (routing != null) {
            if (routing.controller.isCasting() ||
                routing.controller.currentRawCastSession() != null ||
                routing.controller.hasActivePlannedMigration() ||
                routing.speakerCoordinator.isBusy()
            ) {
                return false
            }
        }
        return true
    }

    @VisibleForTesting
    @Synchronized
    internal fun resetForTest(context: Context? = null) {
        val app = registeredApp
        activityCallbacks?.let { cb -> runCatching { app?.unregisterActivityLifecycleCallbacks(cb) } }
        packageReceiver?.let { r -> runCatching { app?.applicationContext?.unregisterReceiver(r) } }
        registeredApp = null
        activityCallbacks = null
        packageReceiver = null
        initialized = false
        baselineFingerprint = null
        castContextInitialized = false
        gmsPackageReplaced = false
        staleLatchedReason = null
        startedActivityCount = 0
        restartInFlight = false
        gmsFingerprintProvider = ::defaultReadGmsFingerprint
        dynamiteProbe = ::defaultProbeDynamite
        nowWallMs = { System.currentTimeMillis() }
        isIdleProvider = ::defaultIsAppIdle
        processKiller = { Process.killProcess(Process.myPid()) }
        restartLauncher = { activity, nextIntent -> PhoneProcessRestartActivity.launch(activity, nextIntent) }
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.clear()?.commit()
    }

    @VisibleForTesting
    internal fun setStartedActivityCountForTest(count: Int) {
        startedActivityCount = count
    }

    @VisibleForTesting
    internal fun setBaselineFingerprintForTest(fingerprint: GmsFingerprint?) {
        baselineFingerprint = fingerprint
    }
}
