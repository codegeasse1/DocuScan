package com.docuscan.app.scan

import android.graphics.Bitmap
import com.docuscan.app.data.PageFormat
import com.docuscan.app.data.PdfQualityPreset
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.min

object PdfExporter {

    /**
     * Streams every page one-by-one into a standards-compliant PDF 1.4 file using
     * [StreamingPdfWriter], keeping peak RAM O(1) even for 10,000+ page books.
     *
     * Each rendered bitmap is scaled to [quality]'s target DPI, optionally converted
     * to grayscale, JPEG-compressed into a reusable buffer, embedded via /DCTDecode,
     * and immediately recycled before advancing to the next page.
     */
    fun createPdf(
        pageCount: Int,
        renderPage: (Int) -> Bitmap?,
        out: OutputStream,
        pageFormat: PageFormat = PageFormat.FIT_TO_IMAGE,
        quality: PdfQualityPreset = PdfQualityPreset.STANDARD,
        onProgress: ((Int, Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ) {
        val writer = StreamingPdfWriter(out)
        val jpegBuf = ByteArrayOutputStream(256 * 1024)
        val jpegQuality = when (quality) {
            PdfQualityPreset.HIGH -> 92
            PdfQualityPreset.STANDARD -> 86
            PdfQualityPreset.SMALL -> 80
            PdfQualityPreset.VERY_SMALL -> 72
        }

        for (idx in 0 until pageCount) {
            if (isCancelled?.invoke() == true) {
                throw InterruptedException("Export cancelled")
            }
            onProgress?.invoke(idx + 1, pageCount)

            val source = renderPage(idx) ?: continue
            var bmp = source
            try {
                if (pageFormat.isFixed) {
                    val (maxW, maxH) = pageFormat.pixelsForDpi(quality.targetDpi)!!
                    bmp = BitmapUtil.downscaleToFit(bmp, maxW, maxH)
                } else {
                    val longEdgePx = (842f / 72f * quality.targetDpi).toInt()
                    bmp = BitmapUtil.downscaleToFit(bmp, longEdgePx, longEdgePx)
                }

                if (quality.forceGrayscale) {
                    val gray = BitmapUtil.toGrayscale(bmp)
                    if (bmp !== source) bmp.recycle()
                    bmp = gray
                }

                val (pwRaw, phRaw) = pageFormat.pageSizePts(bmp.width, bmp.height)
                val landscape = bmp.width > bmp.height
                val pw = if (pageFormat.isFixed && landscape) phRaw else pwRaw
                val ph = if (pageFormat.isFixed && landscape) pwRaw else phRaw

                val scale = min(pw / bmp.width.toFloat(), ph / bmp.height.toFloat()) *
                    if (pageFormat.isFixed) 0.96f else 1f
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val dx = (pw - dw) / 2f
                val dy = (ph - dh) / 2f

                jpegBuf.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegBuf)

                writer.addPage(
                    StreamingPdfWriter.PageSpec(
                        pageWidthPts = pw,
                        pageHeightPts = ph,
                        drawX = dx,
                        drawY = dy,
                        drawW = dw,
                        drawH = dh,
                        pixelW = bmp.width,
                        pixelH = bmp.height,
                        jpegBytes = jpegBuf.toByteArray()
                    )
                )
            } finally {
                if (bmp !== source && !bmp.isRecycled) bmp.recycle()
                if (!source.isRecycled) source.recycle()
            }
        }
        writer.finish()
    }
}
