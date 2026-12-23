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
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.VisibleForTesting
import androidx.core.content.IntentCompat

/**
 * Translucent trampoline Activity running in `:restart` process.
 *
 * Kills the poisoned main process (whose GMS Cast Dynamite classloader was invalidated by a
 * background Play services update), waits for AMS to reap that PID, then launches the requested
 * main-process Activity cleanly from the foreground so Android 14–17 BAL checks pass.
 */
class PhoneProcessRestartActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var pollRunnable: Runnable? = null
    private var completed = false
    private var pollCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val nextIntent = IntentCompat.getParcelableExtra(intent, EXTRA_NEXT_INTENT, Intent::class.java)
        val mainPid = intent.getIntExtra(EXTRA_MAIN_PID, -1)

        val validTarget = nextIntent != null &&
            nextIntent.component?.packageName == packageName
        if (!validTarget) {
            finishAndExit()
            return
        }

        if (mainPid > 0 && mainPid != Process.myPid()) {
            pidKiller(mainPid)
        }
        waitForMainProcessExitThenRelaunch(mainPid, requireNotNull(nextIntent))
    }

    private fun waitForMainProcessExitThenRelaunch(mainPid: Int, nextIntent: Intent) {
        if (completed) return
        val stillAlive = mainPid > 0 && mainPid != Process.myPid() && isPidRunning(mainPid)
        if (stillAlive && pollCount < MAX_POLL_ATTEMPTS) {
            pollCount += 1
            val task = Runnable { waitForMainProcessExitThenRelaunch(mainPid, nextIntent) }
            pollRunnable = task
            handler.postDelayed(task, POLL_INTERVAL_MS)
            return
        }
        pollRunnable = null
        completed = true
        nextIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        runCatching { startActivity(nextIntent) }
        finishAndExit()
    }

    private fun isPidRunning(pid: Int): Boolean {
        val am = getSystemService(ActivityManager::class.java) ?: return false
        return runCatching {
            am.runningAppProcesses?.any { it.pid == pid } == true
        }.getOrDefault(false)
    }

    private fun finishAndExit() {
        pollRunnable?.let(handler::removeCallbacks)
        pollRunnable = null
        completed = true
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        // Keep self-exit runnable independent of onDestroy() so finish() cannot cancel it.
        Handler(Looper.getMainLooper()).postDelayed(
            { pidKiller(Process.myPid()) },
            SELF_EXIT_DELAY_MS
        )
    }

    override fun onDestroy() {
        pollRunnable?.let(handler::removeCallbacks)
        pollRunnable = null
        super.onDestroy()
    }

    internal companion object {
        private const val RESTART_PROCESS_SUFFIX = ":restart"
        internal const val EXTRA_NEXT_INTENT = "com.impostorlabs.streamingradio.EXTRA_NEXT_INTENT"
        internal const val EXTRA_MAIN_PID = "com.impostorlabs.streamingradio.EXTRA_MAIN_PID"
        private const val POLL_INTERVAL_MS = 25L
        private const val MAX_POLL_ATTEMPTS = 20
        private const val SELF_EXIT_DELAY_MS = 250L

        @VisibleForTesting
        internal var pidKiller: (Int) -> Unit = { pid -> Process.killProcess(pid) }

        fun isRestartProcess(context: Context): Boolean {
            val processName = currentProcessName(context)
            return processName?.endsWith(RESTART_PROCESS_SUFFIX) == true
        }

        private fun currentProcessName(context: Context): String? {
            if (Build.VERSION.SDK_INT >= 28) {
                runCatching { Application.getProcessName() }.getOrNull()?.let { return it }
            }
            val pid = Process.myPid()
            val am = context.getSystemService(ActivityManager::class.java) ?: return null
            return runCatching {
                am.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
            }.getOrNull()
        }

        fun launch(activity: Activity, nextIntent: Intent): Boolean = runCatching {
            val restartIntent = Intent(activity, PhoneProcessRestartActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_NEXT_INTENT, nextIntent)
                putExtra(EXTRA_MAIN_PID, Process.myPid())
            }
            activity.startActivity(restartIntent)
            if (Build.VERSION.SDK_INT >= 34) {
                activity.overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                activity.overridePendingTransition(0, 0)
            }
            true
        }.getOrDefault(false)
    }
}
