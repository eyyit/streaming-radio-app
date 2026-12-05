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

package com.impostorlabs.streamingradio.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.appcompat.content.res.AppCompatResources
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.roundToInt

class ArtworkContentProvider() : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        u: Uri,
        p: Array<out String>?,
        s: String?,
        sa: Array<out String>?,
        so: String?
    ): Cursor? {
        val app = context?.applicationContext ?: return null
        authorizeCaller(app, u)
        val address = ArtworkAccessPolicy.parseAddress(
            u.toString(),
            providerAuthority(app)
        ) ?: return null
        val file = try {
            resolveArtwork(app, address)
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        val columns = p?.takeIf { it.isNotEmpty() } ?: arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE
        )
        val row = Array<Any?>(columns.size) { idx ->
            when (columns[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(row) }
    }

    override fun insert(
        uri: Uri,
        values: ContentValues?
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun getType(uri: Uri): String? {
        val providerContext = context ?: return null
        authorizeCaller(providerContext, uri)
        return ArtworkAccessPolicy.parseAddress(
            uri.toString(),
            providerAuthority(providerContext)
        )?.mimeType
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context?.applicationContext
            ?: throw FileNotFoundException("Provider context is unavailable")

        authorizeCaller(app, uri)

        if (mode != "r") {
            throw FileNotFoundException("Artwork supports read mode only")
        }

        val address = ArtworkAccessPolicy.parseAddress(
            uri.toString(),
            providerAuthority(app)
        ) ?: throw FileNotFoundException("Unsupported artwork URI")

        return try {
            val file = resolveArtwork(app, address)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw failure
        } catch (failure: IOException) {
            throw FileNotFoundException("Artwork cannot be opened").apply {
                initCause(failure)
            }
        } catch (failure: SecurityException) {
            throw FileNotFoundException("Artwork access was denied").apply {
                initCause(failure)
            }
        }
    }

    private fun authorizeCaller(context: Context, uri: Uri) {
        val uid = Binder.getCallingUid()
        if (uid == context.applicationInfo.uid) {
            return
        }

        if (
            context.checkCallingUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val pid = Binder.getCallingPid()
        if (
            context.checkPermission(
                "android.permission.MEDIA_CONTENT_CONTROL",
                pid,
                uid
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        if (isTrustedMediaController(context, pid, uid)) {
            return
        }

        throw SecurityException("Caller is not authorized to read artwork")
    }

    private fun isTrustedMediaController(
        context: Context,
        pid: Int,
        uid: Int
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || uid < 0) {
            return false
        }

        return try {
            val packageName = callingPackage ?: return false
            val packages = context.packageManager.getPackagesForUid(uid)
            if (packages?.contains(packageName) != true) {
                return false
            }

            val manager = context.getSystemService(MediaSessionManager::class.java)
                ?: return false
            val remoteUser = MediaSessionManager.RemoteUserInfo(packageName, pid, uid)
            manager.isTrustedForMediaControl(remoteUser)
        } catch (failure: SecurityException) {
            false
        } catch (failure: IllegalArgumentException) {
            false
        }
    }

    private fun resolveArtwork(
        app: Context,
        address: ArtworkAccessPolicy.Address
    ): File {
        return when (address.kind) {
            ArtworkAccessPolicy.RouteKind.TRACK -> {
                if (!AppPreferences(app).onlineArtworkEnabled) {
                    throw FileNotFoundException("Online artwork is disabled")
                }
                resolveNamedFile(app, address)
            }

            ArtworkAccessPolicy.RouteKind.STATION -> resolveStationFile(app, address)

            ArtworkAccessPolicy.RouteKind.CUSTOM -> resolveNamedFile(app, address)

            ArtworkAccessPolicy.RouteKind.DRAWABLE -> synchronized(resourceRenderMonitor) {
                resolveDrawableFile(app, address)
            }
        }
    }

    private fun artworkDirectory(
        app: Context,
        kind: ArtworkAccessPolicy.RouteKind
    ): File {
        val storageRoot = if (kind.cacheBacked) app.cacheDir else app.filesDir
        return File(storageRoot.canonicalFile, kind.directoryName)
    }

    private fun requireDirectPath(file: File) {
        if (file.absoluteFile != file.canonicalFile) {
            throw FileNotFoundException("Artwork links are not allowed")
        }
    }

    private fun checkDirectory(directory: File) {
        requireDirectPath(directory)
        if (directory.exists() && !directory.isDirectory) {
            throw FileNotFoundException("Artwork directory is unavailable")
        }
    }

    private fun validateImageFile(candidate: File, directory: File): File {
        checkDirectory(directory)
        requireDirectPath(candidate)
        return ArtworkAccessPolicy.allowedFile(candidate, listOf(directory))
            ?: throw FileNotFoundException("Artwork file failed validation")
    }

    private fun resolveNamedFile(
        app: Context,
        address: ArtworkAccessPolicy.Address
    ): File {
        val directory = artworkDirectory(app, address.kind)
        return validateImageFile(File(directory, address.name), directory)
    }

    private fun resolveStationFile(
        app: Context,
        address: ArtworkAccessPolicy.Address
    ): File {
        if (!address.usesStationLookup) {
            return resolveNamedFile(app, address)
        }

        val directory = artworkDirectory(app, address.kind)
        checkDirectory(directory)
        requireDirectPath(File(directory, "${address.name}.jpg"))
        requireDirectPath(File(directory, "${address.name}-sample.jpg"))

        val selected = StationArtworkStore.file(app, address.name)
            ?: throw FileNotFoundException("Station artwork is unavailable")
        val directCandidate = File(directory, selected.name)
        if (selected.canonicalFile != directCandidate.canonicalFile) {
            throw FileNotFoundException("Artwork links are not allowed")
        }
        return validateImageFile(directCandidate, directory)
    }

    private fun resolveDrawableFile(
        app: Context,
        address: ArtworkAccessPolicy.Address
    ): File {
        val directory = artworkDirectory(app, address.kind)
        prepareDrawableDirectory(directory)

        val cacheKey = ArtworkAccessPolicy.key(
            "${address.name}:${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}"
        )
        val destination = File(directory, "$cacheKey.png")
        requireDirectPath(destination)

        val edge = minOf(
            DRAWABLE_CANVAS_EDGE_PX,
            ArtworkAccessPolicy.DECODE_EDGE_LIMIT_PX
        )
        reusableDrawable(destination, directory, edge)?.let { return it }

        val drawable = loadDrawable(app, address.name)
        val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        try {
            drawFitted(drawable, bitmap)
            return publishDrawable(bitmap, directory, destination)
        } finally {
            bitmap.recycle()
        }
    }

    private fun prepareDrawableDirectory(directory: File) {
        checkDirectory(directory)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw FileNotFoundException("Drawable cache cannot be created")
        }
        checkDirectory(directory)
    }

    private fun reusableDrawable(
        destination: File,
        directory: File,
        edge: Int
    ): File? {
        return try {
            val validated = validateImageFile(destination, directory)
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(validated.absolutePath, options)

            if (
                options.outWidth == edge &&
                options.outHeight == edge &&
                options.outMimeType == "image/png"
            ) {
                validated
            } else {
                null
            }
        } catch (failure: IOException) {
            null
        } catch (failure: RuntimeException) {
            null
        }
    }

    private fun loadDrawable(app: Context, resourceName: String): Drawable {
        val identifier = app.resources.getIdentifier(
            resourceName,
            "drawable",
            app.packageName
        )
        if (identifier == 0) {
            throw FileNotFoundException("Drawable resource is unavailable")
        }

        return AppCompatResources.getDrawable(app, identifier)?.mutate()
            ?: throw FileNotFoundException("Drawable resource is unavailable")
    }

    private fun drawFitted(drawable: Drawable, bitmap: Bitmap) {
        val intrinsicWidth = drawable.intrinsicWidth
        val intrinsicHeight = drawable.intrinsicHeight
        val sourceWidth = if (intrinsicWidth > 0) intrinsicWidth else bitmap.width
        val sourceHeight = if (intrinsicHeight > 0) intrinsicHeight else bitmap.height

        val scale = minOf(
            bitmap.width.toDouble() / sourceWidth,
            bitmap.height.toDouble() / sourceHeight
        )
        val fittedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, bitmap.width)
        val fittedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, bitmap.height)
        val left = (bitmap.width - fittedWidth) / 2
        val top = (bitmap.height - fittedHeight) / 2

        drawable.setBounds(left, top, left + fittedWidth, top + fittedHeight)
        drawable.draw(Canvas(bitmap))
    }

    private fun publishDrawable(
        bitmap: Bitmap,
        directory: File,
        destination: File
    ): File {
        val temporary = File.createTempFile("artwork-", ".png", directory)
        var publicationFailure: Throwable? = null

        try {
            FileOutputStream(temporary).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IOException("Drawable encoding failed")
                }
            }

            validateImageFile(temporary, directory)
            checkDirectory(directory)
            requireDirectPath(destination)

            if (!temporary.renameTo(destination)) {
                throw IOException("Drawable cache publication failed")
            }

            return validateImageFile(destination, directory)
        } catch (failure: Throwable) {
            // Preserve the original failure if cleanup also fails.
            publicationFailure = failure
            throw failure
        } finally {
            try {
                temporary.delete()
            } catch (cleanupFailure: SecurityException) {
                val originalFailure = publicationFailure
                if (originalFailure == null) {
                    throw cleanupFailure
                }
                if (originalFailure !== cleanupFailure) {
                    originalFailure.addSuppressed(cleanupFailure)
                }
            }
        }
    }

    companion object {
        private const val DRAWABLE_CANVAS_EDGE_PX: Int = 512
        private val resourceRenderMonitor: Any = Any()

        fun providerAuthority(context: Context): String =
            "${context.packageName}.artwork"

        fun contentUriForFile(
            context: Context,
            bucket: String,
            name: String,
            file: File
        ): Uri =
            Uri.parse("content://${providerAuthority(context)}/$bucket/$name")
                .buildUpon()
                .appendQueryParameter("m", file.lastModified().toString())
                .appendQueryParameter("s", file.length().toString())
                .build()

        fun drawableContentUri(context: Context, resName: String): Uri =
            Uri.parse("content://${providerAuthority(context)}/drawable/$resName")
    }
}
