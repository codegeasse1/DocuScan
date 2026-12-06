package com.docuscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.docuscan.app.scan.BitmapUtil
import com.docuscan.app.scan.Cleanup
import com.docuscan.app.scan.WarpTarget
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class PersistedPageMeta(
    val id: Long,
    val width: Int,
    val height: Int,
    val filterId: String = "original",
    val brightness: Float = 0f,
    val contrast: Float = 1f
)

data class PersistedSession(
    val title: String,
    val selectedPage: Int,
    val pages: List<PersistedPageMeta>
)

/**
 * Disk-backed page workspace with bounded LRU memory caches for full-res images
 * and thumbnails, plus atomic session metadata persistence.
 *
 * Allows scanning, reordering, filtering, and exporting multi-thousand-page
 * books (10,000+ pages) without holding all page Bitmaps in RAM.
 */
class PageStore(context: Context) {

    private val dir = File(context.filesDir, "workspace_pages").apply { mkdirs() }
    private val sessionFile = File(context.filesDir, "active_session.json")

    private val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
    private val fullCacheKb = (maxKb / 7).coerceIn(24 * 1024, 96 * 1024)
    private val thumbCacheKb = (maxKb / 24).coerceIn(8 * 1024, 24 * 1024)

    private val fullCache = object : LruCache<Long, Bitmap>(fullCacheKb) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val thumbCache = object : LruCache<Long, Bitmap>(thumbCacheKb) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun pageFile(id: Long): File = File(dir, "page_$id.jpg")
    private fun rawFile(id: Long): File = File(dir, "raw_$id.jpg")
    private fun thumbFile(id: Long): File = File(dir, "thumb_$id.jpg")

    fun hasRaw(id: Long): Boolean = rawFile(id).exists()

    fun saveRawBitmap(id: Long, bitmap: Bitmap) {
        val rf = rawFile(id)
        val tmp = File(dir, "raw_$id.tmp")
        tmp.outputStream().buffered().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
        }
        if (rf.exists()) rf.delete()
        tmp.renameTo(rf)
    }

    fun preserveCurrentAsRawIfMissing(id: Long) {
        val rf = rawFile(id)
        val pf = pageFile(id)
        if (!rf.exists() && pf.exists()) {
            runCatching { pf.copyTo(rf, overwrite = true) }
        }
    }

    fun loadRawOrFull(id: Long): Bitmap? {
        val rf = rawFile(id)
        if (rf.exists()) {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeFile(rf.absolutePath, opts)
            if (bmp != null) return bmp
        }
        return loadFull(id)
    }

    fun rotateRawIfPresent(id: Long, degrees: Int = 90) {
        val rf = rawFile(id)
        if (!rf.exists()) return
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeFile(rf.absolutePath, opts) ?: return
        val rotated = BitmapUtil.rotate(bmp, degrees)
        if (rotated !== bmp) bmp.recycle()
        saveRawBitmap(id, rotated)
        rotated.recycle()
    }

    fun deleteRaw(id: Long) {
        runCatching { rawFile(id).delete() }
    }

    fun savePageBitmap(id: Long, bitmap: Bitmap): Pair<Int, Int> {
        val f = pageFile(id)
        val tmp = File(dir, "page_$id.tmp")
        tmp.outputStream().buffered().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
        }
        if (f.exists()) f.delete()
        tmp.renameTo(f)

        val thumb = BitmapUtil.fitMax(bitmap, 240)
        val tf = thumbFile(id)
        val tTmp = File(dir, "thumb_$id.tmp")
        tTmp.outputStream().buffered().use { out ->
            thumb.compress(Bitmap.CompressFormat.JPEG, 84, out)
        }
        if (tf.exists()) tf.delete()
        tTmp.renameTo(tf)

        fullCache.put(id, bitmap)
        if (thumb !== bitmap) {
            thumbCache.put(id, thumb)
        } else {
            val copy = thumb.copy(Bitmap.Config.ARGB_8888, false)
            if (copy != null) thumbCache.put(id, copy)
        }
        return bitmap.width to bitmap.height
    }

    /**
     * Decodes captured JPEG bytes, applies rotation and optional auto-crop + auto-straighten,
     * writes full + thumbnail files to disk, and immediately frees transient bitmaps.
     */
    fun processAndSaveCapture(
        id: Long,
        bytes: ByteArray,
        rotationDeg: Int,
        maxDim: Int,
        autoCrop: Boolean
    ): Pair<Int, Int>? {
        val decoded = BitmapUtil.decodeBytes(bytes, maxDim) ?: return null
        var work = if (rotationDeg != 0) {
            val r = BitmapUtil.rotate(decoded, rotationDeg)
            if (r !== decoded) decoded.recycle()
            r
        } else {
            decoded
        }

        if (autoCrop) {
            val corners = runCatching { Cleanup.detectCorners(work) }.getOrNull()
            if (corners != null && corners.size == 4) {
                val (outW, outH) = WarpTarget.compute(
                    corners.toTypedArray(),
                    WarpTarget.WarpMode.AUTO_PROJECTIVE,
                    null,
                    work.width,
                    work.height
                )
                val warped = BitmapUtil.perspectiveWarp(work, corners, outW, outH)
                if (warped !== work) work.recycle()
                val leveled = Cleanup.autoStraighten(warped)
                if (leveled !== warped) warped.recycle()
                work = leveled
            }
        }

        val dims = savePageBitmap(id, work)
        return dims
    }

    fun loadFull(id: Long): Bitmap? {
        fullCache.get(id)?.let { if (!it.isRecycled) return it }
        val f = pageFile(id)
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
        fullCache.put(id, bmp)
        return bmp
    }

    /**
     * Loads a display-sized bitmap (capped at [maxDim]) for snappy interactive editor
     * previews when the stored page is very large; returns cached full bitmap if it already fits.
     */
    fun loadPreview(id: Long, maxDim: Int = 1800): Bitmap? {
        fullCache.get(id)?.let { if (!it.isRecycled && maxOf(it.width, it.height) <= maxDim) return it }
        val f = pageFile(id)
        if (!f.exists()) return null
        val bmp = BitmapUtil.decodeFile(f.absolutePath, maxDim) ?: return null
        return bmp
    }

    fun loadThumb(id: Long): Bitmap? {
        thumbCache.get(id)?.let { if (!it.isRecycled) return it }
        val tf = thumbFile(id)
        if (tf.exists()) {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeFile(tf.absolutePath, opts)
            if (bmp != null) {
                thumbCache.put(id, bmp)
                return bmp
            }
        }
        val f = pageFile(id)
        if (!f.exists()) return null
        val bmp = BitmapUtil.decodeFile(f.absolutePath, 240) ?: return null
        thumbCache.put(id, bmp)
        return bmp
    }

    fun deletePage(id: Long) {
        fullCache.remove(id)
        thumbCache.remove(id)
        runCatching { pageFile(id).delete() }
        runCatching { rawFile(id).delete() }
        runCatching { thumbFile(id).delete() }
    }

    fun clearAll() {
        fullCache.evictAll()
        thumbCache.evictAll()
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        runCatching { sessionFile.delete() }
    }

    fun saveSession(session: PersistedSession) {
        try {
            val root = JSONObject().apply {
                put("title", session.title)
                put("selectedPage", session.selectedPage)
                val arr = JSONArray()
                for (p in session.pages) {
                    arr.put(
                        JSONObject().apply {
                            put("id", p.id)
                            put("w", p.width)
                            put("h", p.height)
                            put("filter", p.filterId)
                            put("b", p.brightness.toDouble())
                            put("c", p.contrast.toDouble())
                        }
                    )
                }
                put("pages", arr)
            }
            val tmp = File(sessionFile.parentFile, "active_session.json.tmp")
            tmp.writeText(root.toString())
            if (sessionFile.exists()) sessionFile.delete()
            tmp.renameTo(sessionFile)
        } catch (_: Exception) {
        }
    }

    fun loadSession(): PersistedSession? {
        try {
            if (!sessionFile.exists()) return null
            val root = JSONObject(sessionFile.readText())
            val title = root.optString("title", "")
            val selected = root.optInt("selectedPage", 0)
            val arr = root.optJSONArray("pages") ?: return null
            val pages = ArrayList<PersistedPageMeta>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getLong("id")
                if (!pageFile(id).exists()) continue
                pages.add(
                    PersistedPageMeta(
                        id = id,
                        width = o.optInt("w", 1),
                        height = o.optInt("h", 1),
                        filterId = o.optString("filter", "original"),
                        brightness = o.optDouble("b", 0.0).toFloat(),
                        contrast = o.optDouble("c", 1.0).toFloat()
                    )
                )
            }
            if (pages.isEmpty()) return null
            return PersistedSession(title, selected.coerceIn(0, pages.size - 1), pages)
        } catch (_: Exception) {
            return null
        }
    }
}
