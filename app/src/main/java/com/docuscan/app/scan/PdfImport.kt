package com.docuscan.app.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri

/** Renders the pages of an existing PDF one page at a time so huge PDFs never OOM. */
object PdfImport {

    fun renderStreaming(
        context: Context,
        uri: Uri,
        maxLongEdgePx: Int = 2600,
        onPage: (Bitmap) -> Unit,
        onProgress: ((Int, Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Int {
        return try {
            val fd = context.contentResolver.openFileDescriptor(uri, "r") ?: return 0
            var imported = 0
            fd.use { f ->
                val renderer = PdfRenderer(f)
                val count = renderer.pageCount
                for (i in 0 until count) {
                    if (isCancelled?.invoke() == true) break
                    onProgress?.invoke(i + 1, count)
                    val page = renderer.openPage(i)
                    val maxPt = maxOf(page.width, page.height).toFloat().coerceAtLeast(1f)
                    val scale = (maxLongEdgePx.toFloat() / maxPt).coerceIn(0.1f, 6f)
                    val w = (page.width * scale).toInt().coerceAtLeast(1)
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    try {
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        onPage(bmp)
                        imported++
                    } finally {
                        page.close()
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
                renderer.close()
            }
            imported
        } catch (_: Exception) {
            0
        }
    }
}
