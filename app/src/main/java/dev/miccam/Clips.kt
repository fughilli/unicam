package dev.miccam

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class Clip(val uri: Uri, val takenMs: Long, val bytes: Long, val photo: Boolean)

/** The clips and photos this app has saved, newest first. Reading an app's own files needs no permission. */
class Clips(private val context: Context) {
    suspend fun list(): List<Clip> = withContext(Dispatchers.IO) {
        val c = MediaStore.Files.FileColumns._ID
        val type = MediaStore.Files.FileColumns.MEDIA_TYPE
        val out = mutableListOf<Clip>()
        context.contentResolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
            arrayOf(c, MediaStore.Video.Media.DATE_TAKEN, MediaStore.Video.Media.SIZE, type),
            "$type IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) AND ${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ?",
            arrayOf("DCIM/MicCam/", context.packageName), "${MediaStore.Video.Media.DATE_ADDED} DESC, $c DESC",
        )?.use {
            while (it.moveToNext()) {
                val photo = it.getInt(3) == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                val table = if (photo) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                out += Clip(ContentUris.withAppendedId(table, it.getLong(0)), it.getLong(1), it.getLong(2), photo)
            }
        }
        out
    }

    /** Saves a photo and, when given, its temperatures as `Documents/MicCam/<same name>.csv`. */
    suspend fun savePhoto(bitmap: Bitmap, csv: String?): Uri = withContext(Dispatchers.IO) {
        val name = "MicCam_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val saved = write(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "$name.jpg", "image/jpeg", "DCIM/MicCam") {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "Could not encode the photo" }
        }
        if (csv != null) write(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "$name.csv", "text/csv", "Documents/MicCam") { it.write(csv.toByteArray()) }
        saved
    }

    private fun write(table: Uri, name: String, mime: String, folder: String, body: (OutputStream) -> Unit): Uri {
        val r = context.contentResolver
        val uri = checkNotNull(r.insert(table, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            if (mime.startsWith("image")) put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })) { "Could not create a file" }
        try {
            checkNotNull(r.openOutputStream(uri)) { "Could not open the file" }.use(body)
            r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { r.delete(uri, null, null) }
            throw e
        }
    }

    suspend fun thumbnail(uri: Uri, px: Int): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.loadThumbnail(uri, Size(px, px), null) }.getOrNull()
    }

    suspend fun delete(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
    }
}
