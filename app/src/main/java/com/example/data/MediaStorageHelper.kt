package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

data class ImportedMediaInfo(
    val localPath: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int
)

object MediaStorageHelper {
    private const val MEDIA_DIR = "vcam_media"
    private const val VIDEO_PREFIX = "vcam_video_"
    private const val IMAGE_PREFIX = "vcam_img_"
    private const val LEGACY_VIDEO_FILE = "vcam_active_video.mp4"
    private const val LEGACY_IMAGE_FILE = "vcam_active_image.png"
    private const val MAX_IMAGE_DIM = 2048

    private fun getMediaDir(context: Context): File =
        File(context.filesDir, MEDIA_DIR).apply { mkdirs() }

    fun getActiveMediaFile(context: Context, isVideo: Boolean): File {
        val dir = getMediaDir(context)
        val prefix = if (isVideo) VIDEO_PREFIX else IMAGE_PREFIX
        val legacyName = if (isVideo) LEGACY_VIDEO_FILE else LEGACY_IMAGE_FILE
        val matching = dir.listFiles { f ->
            f.isFile && (f.name.startsWith(prefix) || f.name == legacyName)
        }?.maxByOrNull { it.lastModified() }
        return matching ?: File(dir, legacyName)
    }

    suspend fun probeMediaFile(file: File, isVideo: Boolean): ImportedMediaInfo? =
        withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext null
            runCatching {
                if (isVideo) {
                    var width = 1280
                    var height = 720
                    var rotation = 0
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                            ?.toIntOrNull() ?: 1280
                        val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                            ?.toIntOrNull() ?: 720
                        rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                            ?.toIntOrNull() ?: 0
                        if (rotation == 90 || rotation == 270) {
                            width = rawH
                            height = rawW
                        } else {
                            width = rawW
                            height = rawH
                        }
                    } finally {
                        runCatching { retriever.release() }
                    }
                    ImportedMediaInfo(
                        localPath = file.absolutePath,
                        displayName = file.name,
                        width = width,
                        height = height,
                        rotationDegrees = rotation
                    )
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    ImportedMediaInfo(
                        localPath = file.absolutePath,
                        displayName = file.name,
                        width = bounds.outWidth.coerceAtLeast(1),
                        height = bounds.outHeight.coerceAtLeast(1),
                        rotationDegrees = 0
                    )
                }
            }.getOrNull()
        }

    suspend fun importMedia(context: Context, uri: Uri, isVideo: Boolean): ImportedMediaInfo? =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = getMediaDir(context)
                val ts = System.currentTimeMillis()
                val displayName = resolveDisplayName(context, uri)
                    ?: if (isVideo) "VirtualVideo.mp4" else "VirtualImage.jpg"

                if (isVideo) {
                    val dest = File(dir, "$VIDEO_PREFIX$ts.mp4")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(dest).use { output ->
                            input.copyTo(output, bufferSize = 128 * 1024)
                        }
                    } ?: return@withContext null

                    cleanupOldFiles(dir, VIDEO_PREFIX, LEGACY_VIDEO_FILE, keep = dest)

                    var width = 1280
                    var height = 720
                    var rotation = 0
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(dest.absolutePath)
                        val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                            ?.toIntOrNull() ?: 1280
                        val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                            ?.toIntOrNull() ?: 720
                        rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                            ?.toIntOrNull() ?: 0
                        if (rotation == 90 || rotation == 270) {
                            width = rawH
                            height = rawW
                        } else {
                            width = rawW
                            height = rawH
                        }
                    } finally {
                        runCatching { retriever.release() }
                    }

                    ImportedMediaInfo(
                        localPath = dest.absolutePath,
                        displayName = displayName,
                        width = width,
                        height = height,
                        rotationDegrees = rotation
                    )
                } else {
                    val tempFile = File(dir, "tmp_import_$ts")
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(tempFile).use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        } ?: return@withContext null

                        val exifOrientation = runCatching {
                            ExifInterface(tempFile.absolutePath)
                                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(tempFile.absolutePath, bounds)
                        val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_IMAGE_DIM)

                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSize
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val decoded = BitmapFactory.decodeFile(tempFile.absolutePath, decodeOpts)
                            ?: return@withContext null
                        val oriented = applyExifOrientation(decoded, exifOrientation)
                        if (oriented !== decoded) decoded.recycle()

                        val dest = File(dir, "$IMAGE_PREFIX$ts.jpg")
                        FileOutputStream(dest).use { out ->
                            oriented.compress(Bitmap.CompressFormat.JPEG, 95, out)
                        }
                        val finalW = oriented.width
                        val finalH = oriented.height
                        oriented.recycle()

                        cleanupOldFiles(dir, IMAGE_PREFIX, LEGACY_IMAGE_FILE, keep = dest)

                        ImportedMediaInfo(
                            localPath = dest.absolutePath,
                            displayName = displayName,
                            width = finalW,
                            height = finalH,
                            rotationDegrees = 0
                        )
                    } finally {
                        runCatching { tempFile.delete() }
                    }
                }
            }.getOrNull()
        }

    private fun cleanupOldFiles(dir: File, prefix: String, legacyName: String, keep: File) {
        dir.listFiles()?.forEach { file ->
            if (file.isFile &&
                file.absolutePath != keep.absolutePath &&
                (file.name.startsWith(prefix) || file.name == legacyName)
            ) {
                runCatching { file.delete() }
            }
        }
    }

    private fun computeInSampleSize(rawW: Int, rawH: Int, maxDim: Int): Int {
        var sample = 1
        val maxSide = max(rawW, rawH)
        while (maxSide / sample > maxDim * 2) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        }.getOrNull()
    }
}
