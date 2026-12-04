package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.playback.StationArtworkStore
import java.io.IOException

/** A station-specific fallback when the playlist supplies no usable logo. */
internal class PhoneStationArtwork(name: String) : Drawable() {
    private val initials = name.split(Regex("\\s+")).mapNotNull { word ->
        word.firstOrNull { it.isLetterOrDigit() }
    }.take(2).joinToString("").uppercase().ifBlank { "FM" }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PhoneUi.TEXT
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.clipRect(bounds)
        canvas.drawColor(PhoneUi.SURFACE)
        paint.textSize = minOf(bounds.width(), bounds.height()) * .36f
        val baseline = bounds.exactCenterY() - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(initials, bounds.exactCenterX(), baseline, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun equals(other: Any?): Boolean = other is PhoneStationArtwork && other.initials == initials
    override fun hashCode(): Int = initials.hashCode()
    override fun toString() = "station-initials:$initials"
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }

    @Deprecated("Drawable opacity is unused")
    override fun getOpacity() = PixelFormat.OPAQUE
}

/**
 * Resolves the display URI for a station on phone screens.
 *
 * Uses custom artwork or a validated high-resolution store image when present;
 * otherwise falls back to the station's playlist logo URL when online artwork
 * is enabled and the station has not been switched to generic initials.
 */
internal fun SessionMetadataComposer.phoneStationArtworkUri(
    context: Context,
    prefs: AppPreferences,
    station: RadioStation
): Uri? {
    val stored = stationArtworkUri(station)
    if (prefs.customArtworkPath(station.channelId) != null) return stored
    if (BuildConfig.IS_AUTOMOTIVE ||
        !prefs.onlineArtworkEnabled ||
        StationArtworkStore.isGeneric(context, station) ||
        StationArtworkStore.hasDownloaded(context, station)
    ) {
        return stored
    }
    val suppliedUrl = station.artworkLink?.takeIf { it.isNotBlank() } ?: return stored
    val checkedUrl = try {
        SafeHttp.checkedUrl(
            suppliedUrl,
            allowHttp = BuildConfig.DEBUG
        )
    } catch (_: IOException) {
        return stored
    }
    return Uri.parse(checkedUrl.toString())
}
