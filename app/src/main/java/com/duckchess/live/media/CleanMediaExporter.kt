package com.duckchess.live.media

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Zero-footprint Android gallery exporter for clean gameplay screenshots,
 * clean screen recordings, and VietQR banking images.
 *
 * Invariant: Exported clean screenshots and recordings never embed application
 * branding in filenames, folder paths, MediaStore columns, or binary headers.
 */
object CleanMediaExporter {

    private const val TIMESTAMP_PATTERN = "yyyyMMdd_HHmmss"
    private const val SCREENSHOTS_SUBDIR = "Screenshots"
    private const val RECORDINGS_SUBDIR = "ScreenRecordings"
    private const val MIME_PNG = "image/png"
    private const val MIME_MP4 = "video/mp4"
    private const val COPY_BUFFER_BYTES = 64 * 1024

    fun buildCleanScreenshotFileName(nowMillis: Long = System.currentTimeMillis()): String {
        return "Screenshot_${formatTimestamp(nowMillis)}.png"
    }

    fun buildCleanVideoFileName(nowMillis: Long = System.currentTimeMillis()): String {
        return "Screen_Recording_${formatTimestamp(nowMillis)}.mp4"
    }

    fun exportCleanScreenshot(context: Context, bitmap: Bitmap): Result<Uri> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return Result.failure(IllegalArgumentException("Invalid or recycled screenshot bitmap"))
        }
        val fileName = buildCleanScreenshotFileName()
        return exportPngBitmap(
            context = context,
            bitmap = bitmap,
            fileName = fileName,
            picturesSubDir = SCREENSHOTS_SUBDIR
        )
    }

    fun exportCleanVideo(context: Context, tempMp4File: File): Result<Uri> {
        return try {
            if (!tempMp4File.exists() || !tempMp4File.isFile || tempMp4File.length() <= 0L) {
                throw IOException("Temporary MP4 file does not exist or is empty")
            }
            val fileName = buildCleanVideoFileName()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportVideoApi29(context, tempMp4File, fileName)
            } else {
                exportVideoLegacy(context, tempMp4File, fileName)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            try {
                if (tempMp4File.exists()) {
                    tempMp4File.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun exportQrImageToGallery(context: Context, bitmap: Bitmap, payCode: String): Result<Uri> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return Result.failure(IllegalArgumentException("Invalid or recycled QR bitmap"))
        }
        val sanitizedCode = payCode.trim()
            .replace(Regex("[^A-Za-z0-9_-]"), "")
            .ifEmpty { formatTimestamp(System.currentTimeMillis()) }
        val fileName = "VietQR_${sanitizedCode}.png"
        return exportPngBitmap(
            context = context,
            bitmap = bitmap,
            fileName = fileName,
            picturesSubDir = null
        )
    }

    private fun formatTimestamp(nowMillis: Long): String {
        return SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).format(Date(nowMillis))
    }

    private fun exportPngBitmap(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        picturesSubDir: String?
    ): Result<Uri> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportPngApi29(context, bitmap, fileName, picturesSubDir)
            } else {
                exportPngLegacy(context, bitmap, fileName, picturesSubDir)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportPngApi29(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        picturesSubDir: String?
    ): Result<Uri> {
        val resolver = context.contentResolver
        val relativePath = if (picturesSubDir.isNullOrEmpty()) {
            Environment.DIRECTORY_PICTURES
        } else {
            "${Environment.DIRECTORY_PICTURES}/$picturesSubDir"
        }
        val nowSeconds = System.currentTimeMillis() / 1000L
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG)
            put(MediaStore.Images.Media.DATE_ADDED, nowSeconds)
            put(MediaStore.Images.Media.DATE_MODIFIED, nowSeconds)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: run {
                val fallbackName = appendCollisionSuffix(fileName)
                values.put(MediaStore.Images.Media.DISPLAY_NAME, fallbackName)
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            }
            ?: throw IOException("Unable to create MediaStore image entry")

        writeToInsertedUriOrDelete(resolver, uri) { stream ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                throw IOException("Failed to encode PNG stream")
            }
        }
        try {
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
            return Result.success(uri)
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun exportPngLegacy(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        picturesSubDir: String?
    ): Result<Uri> {
        val resolver = context.contentResolver
        val nowSeconds = System.currentTimeMillis() / 1000L
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG)
            put(MediaStore.Images.Media.DATE_ADDED, nowSeconds)
            put(MediaStore.Images.Media.DATE_MODIFIED, nowSeconds)
        }
        val insertedUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (_: Throwable) {
            null
        }
        if (insertedUri != null) {
            writeToInsertedUriOrDelete(resolver, insertedUri) { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IOException("Failed to encode PNG stream")
                }
            }
            return Result.success(insertedUri)
        }

        val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val targetDir = if (picturesSubDir.isNullOrEmpty()) {
            picturesRoot
        } else {
            File(picturesRoot, picturesSubDir)
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create Pictures output directory")
        }
        val outFile = resolveUniqueLegacyFile(targetDir, fileName)
        try {
            FileOutputStream(outFile).use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IOException("Failed to encode PNG file")
                }
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (_: Throwable) {
                }
            }
            MediaScannerConnection.scanFile(
                context.applicationContext ?: context,
                arrayOf(outFile.absolutePath),
                arrayOf(MIME_PNG),
                null
            )
            return Result.success(Uri.fromFile(outFile))
        } catch (t: Throwable) {
            try {
                if (outFile.exists()) outFile.delete()
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportVideoApi29(
        context: Context,
        tempMp4File: File,
        fileName: String
    ): Result<Uri> {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MOVIES}/$RECORDINGS_SUBDIR"
        val nowSeconds = System.currentTimeMillis() / 1000L
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, MIME_MP4)
            put(MediaStore.Video.Media.DATE_ADDED, nowSeconds)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSeconds)
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: run {
                val fallbackName = appendCollisionSuffix(fileName)
                values.put(MediaStore.Video.Media.DISPLAY_NAME, fallbackName)
                resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            }
            ?: throw IOException("Unable to create MediaStore video entry")

        writeToInsertedUriOrDelete(resolver, uri) { output ->
            FileInputStream(tempMp4File).use { input ->
                input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
            }
        }
        try {
            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
            return Result.success(uri)
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun exportVideoLegacy(
        context: Context,
        tempMp4File: File,
        fileName: String
    ): Result<Uri> {
        val resolver = context.contentResolver
        val nowSeconds = System.currentTimeMillis() / 1000L
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, MIME_MP4)
            put(MediaStore.Video.Media.DATE_ADDED, nowSeconds)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSeconds)
        }
        val insertedUri = try {
            resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        } catch (_: Throwable) {
            null
        }
        if (insertedUri != null) {
            writeToInsertedUriOrDelete(resolver, insertedUri) { output ->
                FileInputStream(tempMp4File).use { input ->
                    input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
                }
            }
            return Result.success(insertedUri)
        }

        val moviesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val targetDir = File(moviesRoot, RECORDINGS_SUBDIR)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create ScreenRecordings output directory")
        }
        val outFile = resolveUniqueLegacyFile(targetDir, fileName)
        try {
            FileInputStream(tempMp4File).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
                    output.flush()
                    try {
                        output.fd.sync()
                    } catch (_: Throwable) {
                    }
                }
            }
            MediaScannerConnection.scanFile(
                context.applicationContext ?: context,
                arrayOf(outFile.absolutePath),
                arrayOf(MIME_MP4),
                null
            )
            return Result.success(Uri.fromFile(outFile))
        } catch (t: Throwable) {
            try {
                if (outFile.exists()) outFile.delete()
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    internal fun writeToInsertedUriOrDelete(
        resolver: ContentResolver,
        uri: Uri,
        writer: (OutputStream) -> Unit
    ) {
        try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw IOException("Unable to open MediaStore output stream")
            outStream.use { stream ->
                writer(stream)
                stream.flush()
            }
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    private fun resolveUniqueLegacyFile(dir: File, desiredName: String): File {
        val initial = File(dir, desiredName)
        if (!initial.exists()) return initial
        val dotIndex = desiredName.lastIndexOf('.')
        val stem = if (dotIndex > 0) desiredName.substring(0, dotIndex) else desiredName
        val ext = if (dotIndex > 0) desiredName.substring(dotIndex) else ""
        for (suffix in 1..999) {
            val candidate = File(dir, "${stem}_$suffix$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "${stem}_${System.currentTimeMillis() % 100000L}$ext")
    }

    private fun appendCollisionSuffix(fileName: String): String {
        val dotIndex = fileName.lastIndexOf('.')
        val stem = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        val token = (System.currentTimeMillis() % 1000L).toString().padStart(3, '0')
        return "${stem}_$token$ext"
    }
}
