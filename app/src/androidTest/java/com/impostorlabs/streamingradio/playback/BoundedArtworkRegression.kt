package com.impostorlabs.streamingradio.playback

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader

/** Exercises the production decoder with real Android image bytes. */
object BoundedArtworkRegression {
    fun run() {
        val source = Bitmap.createBitmap(4096, 1024, Bitmap.Config.ARGB_8888)
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                check(source.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { source.recycle() }
        val decoded = checkNotNull(BitmapArtworkLoader.decodeBounded(bytes))
        try {
            check(decoded.width == 1024 && decoded.height == 256) {
                "Large artwork must be sampled before pixel allocation"
            }
        } finally { decoded.recycle() }
        check(BitmapArtworkLoader.decodeBounded(ByteArray(ArtworkAccessPolicy.MAX_BYTES + 1)) == null)
        check(BitmapArtworkLoader.decodeBounded(byteArrayOf(1, 2, 3)) == null)
    }
}
