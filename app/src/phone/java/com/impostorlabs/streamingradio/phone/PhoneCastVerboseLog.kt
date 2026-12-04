package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.util.Log
import com.impostorlabs.streamingradio.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verbose diagnostic trace logger for test-phone Cast debugging.
 * Writes every Cast session, MR2 route, coordinator, and dialog layout/scroll event to:
 *  1. logcat tag `SRCastTrace` (`adb logcat -d -s SRCastTrace:I`)
 *  2. app-external file `/sdcard/Android/data/com.impostorlabs.streamingradio/files/cast-trace.log`
 *     (`adb pull /sdcard/Android/data/com.impostorlabs.streamingradio/files/cast-trace.log`)
 *
 * Flip [ENABLED] to `false` before shipping a public Play Store release.
 */
internal object PhoneCastVerboseLog {
    internal const val ENABLED = false
    private const val LOGCAT_TAG = "SRCastTrace"
    private const val FILE_NAME = "cast-trace.log"
    private const val PREV_FILE_NAME = "cast-trace.prev.log"
    private const val MAX_FILE_BYTES = 1_500_000L

    @Volatile
    private var logFile: File? = null
    private val initialized = AtomicBoolean(false)
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SR-CastTrace").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (!ENABLED) return
        val app = context.applicationContext ?: context
        if (logFile == null) {
            runCatching {
                val baseDir = app.getExternalFilesDir(null) ?: app.filesDir
                if (!baseDir.exists()) baseDir.mkdirs()
                logFile = File(baseDir, FILE_NAME)
            }
        }
        if (initialized.compareAndSet(false, true)) {
            log(
                "Session",
                "=== TRACE START version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                    "file=${logFile?.absolutePath ?: "none"} ==="
            )
        }
    }

    fun log(area: String, message: String) {
        if (!ENABLED) return
        val clean = message.replace('\n', ' ').replace('\r', ' ')
        val line = "${timestamp()} [$area] $clean"
        runCatching { Log.i(LOGCAT_TAG, "[$area] $clean") }
        val target = logFile ?: return
        runCatching {
            writer.execute {
                runCatching {
                    if (target.exists() && target.length() >= MAX_FILE_BYTES) {
                        val prev = File(target.parentFile, PREV_FILE_NAME)
                        if (prev.exists()) prev.delete()
                        target.renameTo(prev)
                    }
                    FileOutputStream(target, true).use { out ->
                        out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
}
