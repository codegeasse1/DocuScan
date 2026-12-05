package com.docuscan.app.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import java.io.File

object BitmapUtil {

    fun fitMax(src: Bitmap, maxDim: Int): Bitmap {
        val m = maxOf(src.width, src.height)
        if (m <= maxDim) return src
        val scale = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
    }

    fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    fun rotate90(src: Bitmap): Bitmap = rotate(src, 90)

    fun crop(src: Bitmap, r: Rect): Bitmap {
        val left = r.left.coerceIn(0, src.width - 1)
        val top = r.top.coerceIn(0, src.height - 1)
        val w = r.width().coerceAtMost(src.width - left)
        val h = r.height().coerceAtMost(src.height - top)
        if (w <= 0 || h <= 0) return src
        return Bitmap.createBitmap(src, left, top, w, h)
    }

    /**
     * High-precision perspective warp mapping the four corners (TL,TR,BR,BL in bitmap coords)
     * onto an upright rectangle [outW x outH]. Uses OpenCV double-precision homography with
     * cubic/linear resampling when available, falling back to Android Matrix.setPolyToPoly.
     */
    fun perspectiveWarp(src: Bitmap, quad: List<android.graphics.PointF>, outW: Int = src.width, outH: Int = src.height): Bitmap {
        if (quad.size != 4) return src
        val targetW = outW.coerceAtLeast(2)
        val targetH = outH.coerceAtLeast(2)
        if (Cleanup.ensureLoaded()) {
            val warped = Cleanup.warpPerspective(src, quad, targetW, targetH)
            if (warped != null) return warped
        }
        val srcPts = floatArrayOf(
            quad[0].x, quad[0].y,
            quad[1].x, quad[1].y,
            quad[2].x, quad[2].y,
            quad[3].x, quad[3].y
        )
        val dstPts = floatArrayOf(
            0f, 0f,
            targetW.toFloat(), 0f,
            targetW.toFloat(), targetH.toFloat(),
            0f, targetH.toFloat()
        )
        val m = Matrix()
        if (!m.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
            return crop(src, boundingRect(quad, src.width, src.height))
        }
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.drawColor(android.graphics.Color.WHITE)
        c.drawBitmap(src, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /**
     * Splits a two-page open book spread into Left and Right pages, with a small
     * center gutter overlap so inner-margin text is never clipped.
     */
    fun splitBookSpread(src: Bitmap, overlapFraction: Float = 0.015f): Pair<Bitmap, Bitmap> {
        val w = src.width
        val h = src.height
        val overlap = (w * overlapFraction).toInt().coerceAtLeast(0)
        val mid = w / 2
        val leftW = (mid + overlap).coerceIn(1, w)
        val rightStart = (mid - overlap).coerceIn(0, w - 1)
        val rightW = (w - rightStart).coerceAtLeast(1)
        val left = Bitmap.createBitmap(src, 0, 0, leftW, h)
        val right = Bitmap.createBitmap(src, rightStart, 0, rightW, h)
        return left to right
    }

    /** Downscale to fit within maxW x maxH (preserving aspect); no-op when already smaller. */
    fun downscaleToFit(src: Bitmap, maxW: Int, maxH: Int): Bitmap {
        if (src.width <= maxW && src.height <= maxH) return src
        val s = minOf(maxW.toFloat() / src.width, maxH.toFloat() / src.height)
        val w = (src.width * s).toInt().coerceAtLeast(1)
        val h = (src.height * s).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    /** Luminance-only copy. */
    fun toGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        val p = android.graphics.Paint().apply { colorFilter = android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix(floatArrayOf(
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ))
        ) }
        c.drawBitmap(src, 0f, 0f, p)
        return out
    }

    private fun boundingRect(quad: List<android.graphics.PointF>, w: Int, h: Int): Rect {
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = 0f
        var b = 0f
        for (p in quad) {
            l = minOf(l, p.x); t = minOf(t, p.y); r = maxOf(r, p.x); b = maxOf(b, p.y)
        }
        val left = l.toInt().coerceIn(0, w - 1)
        val top = t.toInt().coerceIn(0, h - 1)
        return Rect(left, top, r.toInt().coerceIn(left + 1, w), b.toInt().coerceIn(top + 1, h))
    }

    /** Load a bitmap from any uri (content or file), honoring EXIF rotation, capped at maxDim. */
    fun loadFromUri(context: Context, uri: Uri, maxDim: Int = 2000): Bitmap? {
        val tmp = File(context.cacheDir, "pick_${System.currentTimeMillis()}.jpg")
        try {
            val ins = context.contentResolver.openInputStream(uri) ?: return null
            ins.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            val bmp = decodeFile(tmp.absolutePath, maxDim) ?: return null
            val orientation = try {
                val ei = ExifInterface(tmp.absolutePath)
                when (ei.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } catch (e: Exception) {
                0
            }
            tmp.delete()
            return if (orientation != 0) rotate(bmp, orientation) else bmp
        } catch (e: Exception) {
            tmp.delete()
            return null
        }
    }

    fun decodeFile(path: String, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
        val o2 = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(path, o2)
    }

    /**
     * Decode JPEG/PNG bytes, downsampling only as much as needed to fit [maxDim] on the
     * long edge. Two passes so a huge camera capture is never fully materialised just to
     * be scaled down afterwards - saves a lot of memory and stays at full quality when
     * the capture already fits.
     */
    fun decodeBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }
}
