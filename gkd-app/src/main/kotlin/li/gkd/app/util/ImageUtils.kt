package li.gkd.app.util

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import li.gkd.app.app
import li.gkd.app.permission.PermissionStates
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

val webpLossyCompressFormat = if (AndroidTarget.R) {
    Bitmap.CompressFormat.WEBP_LOSSY
} else {
    @Suppress("DEPRECATION")
    Bitmap.CompressFormat.WEBP
}

object ImageUtils {
    fun save2Album(
        src: Bitmap,
        quality: Int = 85,
        format: Bitmap.CompressFormat = webpLossyCompressFormat,
        recycle: Boolean = true,
    ): Boolean {
        val safeDirName = app.packageName
        val suffix = when {
            Bitmap.CompressFormat.JPEG == format -> "JPG"
            format.name.startsWith("WEBP") -> "WEBP"
            else -> format.name
        }
        val fileName = System.currentTimeMillis().toString() + "_" + quality + "." + suffix
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (!PermissionStates.writeExternalStorage.updateAndGet()) {
                return false
            }
            val picDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
            val destFile = File(picDir, "$safeDirName/$fileName")
            if (!writeAlbumFile(destFile) { src.compress(format, quality, it) }) {
                return false
            }
            if (recycle && !src.isRecycled) {
                src.recycle()
            }
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            intent.setData(("file://" + destFile.absolutePath).toUri())
            app.sendBroadcast(intent)
            return true
        } else {
            val contentValues = ContentValues()
            contentValues.put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            contentValues.put(MediaStore.Images.Media.MIME_TYPE, "image/*")
            val contentUri: Uri
            if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
                contentUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            } else {
                contentUri = MediaStore.Images.Media.INTERNAL_CONTENT_URI
            }
            contentValues.put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_DCIM + "/" + safeDirName
            )
            contentValues.put(MediaStore.MediaColumns.IS_PENDING, 1)
            return writePendingMediaItem(
                insert = { app.contentResolver.insert(contentUri, contentValues) },
                openOutputStream = { app.contentResolver.openOutputStream(it) },
                write = { src.compress(format, quality, it) },
                publish = {
                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    app.contentResolver.update(it, contentValues, null, null) > 0
                },
                delete = { app.contentResolver.delete(it, null, null) },
            )
        }

    }

    // API < 29 writes DCIM/<package> directly: the directory may not exist yet, and a failed encode must not leave a partial image.
    internal fun writeAlbumFile(destFile: File, write: (OutputStream) -> Boolean): Boolean {
        val parent = destFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            return false
        }
        val written = try {
            BufferedOutputStream(FileOutputStream(destFile)).use(write)
        } catch (e: IOException) {
            e.printStackTrace()
            false
        }
        if (!written) {
            destFile.delete()
        }
        return written
    }

    // API 29+ publishes the pending MediaStore row only after the encoded stream is closed; any failure removes the row.
    internal fun <T : Any> writePendingMediaItem(
        insert: () -> T?,
        openOutputStream: (T) -> OutputStream?,
        write: (OutputStream) -> Boolean,
        publish: (T) -> Boolean,
        delete: (T) -> Unit,
    ): Boolean {
        val item = insert() ?: return false
        try {
            val written = openOutputStream(item)?.use(write) ?: false
            if (written && publish(item)) {
                return true
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            delete(item)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }
}
