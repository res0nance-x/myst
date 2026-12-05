package com.myst.app.encoding

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/**
 * Android Bitmap conversion, center-crop loading, and lossless PNG export/share helpers.
 */
object PosterMediaHelper {

    private fun readExifRotationDegrees(context: Context, uri: Uri): Int {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        }.getOrDefault(0)
    }

    fun readImageDimensions(context: Context, uri: Uri): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val rotDeg = readExifRotationDegrees(context, uri)
        val displayW = if (rotDeg == 90 || rotDeg == 270) bounds.outHeight else bounds.outWidth
        val displayH = if (rotDeg == 90 || rotDeg == 270) bounds.outWidth else bounds.outHeight
        return displayW to displayH
    }

    fun isImageLandscape(context: Context, uri: Uri): Boolean {
        return readImageDimensions(context, uri)?.let { (w, h) -> w > h } ?: false
    }

    fun decodeBitmapCenterCrop(
        context: Context,
        uri: Uri,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val rotDeg = readExifRotationDegrees(context, uri)
        val displayW = if (rotDeg == 90 || rotDeg == 270) bounds.outHeight else bounds.outWidth
        val displayH = if (rotDeg == 90 || rotDeg == 270) bounds.outWidth else bounds.outHeight

        var sampleSize = 1
        while (displayW / (sampleSize * 2) >= targetWidth &&
            displayH / (sampleSize * 2) >= targetHeight
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodedRaw = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val decoded = if (rotDeg != 0) {
            val matrix = Matrix().apply { postRotate(rotDeg.toFloat()) }
            Bitmap.createBitmap(decodedRaw, 0, 0, decodedRaw.width, decodedRaw.height, matrix, true).also {
                if (it !== decodedRaw) decodedRaw.recycle()
            }
        } else {
            decodedRaw
        }

        val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val srcW = decoded.width.toFloat()
        val srcH = decoded.height.toFloat()
        val scale = max(targetWidth / srcW, targetHeight / srcH)
        val cropW = (targetWidth / scale).toInt().coerceAtLeast(1)
        val cropH = (targetHeight / scale).toInt().coerceAtLeast(1)
        val left = ((decoded.width - cropW) / 2).coerceAtLeast(0)
        val top = ((decoded.height - cropH) / 2).coerceAtLeast(0)

        val srcRect = Rect(left, top, (left + cropW).coerceAtMost(decoded.width), (top + cropH).coerceAtMost(decoded.height))
        val dstRect = Rect(0, 0, targetWidth, targetHeight)
        canvas.drawBitmap(decoded, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
        if (decoded !== result) {
            decoded.recycle()
        }
        return result
    }

    fun bitmapToArgb(bitmap: Bitmap): IntArray {
        val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val pixels = IntArray(argbBitmap.width * argbBitmap.height)
        argbBitmap.getPixels(pixels, 0, argbBitmap.width, 0, 0, argbBitmap.width, argbBitmap.height)
        if (argbBitmap !== bitmap) {
            argbBitmap.recycle()
        }
        return pixels
    }

    fun argbToBitmap(argb: IntArray, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(argb, 0, width, 0, 0, width, height)
        return bmp
    }

    fun savePngToGallery(context: Context, bitmap: Bitmap, fileName: String): Uri? {
        val safeName = if (fileName.endsWith(".png", ignoreCase = true)) fileName else "$fileName.png"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Myst")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "Myst")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, safeName)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
    }

    fun createSharePngUri(context: Context, bitmap: Bitmap, fileName: String): Uri {
        val safeName = if (fileName.endsWith(".png", ignoreCase = true)) fileName else "$fileName.png"
        val exportDir = File(context.cacheDir, "exports")
        if (!exportDir.exists()) exportDir.mkdirs()
        val file = File(exportDir, safeName)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
}
