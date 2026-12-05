package com.docuscan.app.scan

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.docuscan.app.DocViewModel
import com.docuscan.app.data.PageFormat
import com.docuscan.app.data.PdfQualityPreset
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Exporter {

    data class Result(
        val pdfUri: Uri?,
        val jpgUris: List<Uri>,
        val shareFile: File?,
        val cancelled: Boolean = false
    )

    /**
     * Loads page [index] from disk, applies filter + adjustments + Auto-enhance,
     * returning a fresh Bitmap ready for export. Caller owns recycling.
     */
    private fun renderPage(vm: DocViewModel, index: Int, autoEnhance: Boolean): Bitmap? {
        val page = vm.pages.getOrNull(index) ?: return null
        val src = vm.pageStore.loadFull(page.id) ?: return null
        val base = applyFilter(src, page.filterId, page.brightness, page.contrast)
        val out = if (autoEnhance) AutoEnhance.apply(base) else base
        if (out !== base && base !== src && !base.isRecycled) {
            base.recycle()
        }
        // Return a fresh/owned copy if no transform allocated a new Bitmap so PdfExporter
        // never recycles a Bitmap still referenced by PageStore's LRU cache.
        return if (out === src) out.copy(Bitmap.Config.ARGB_8888, false) else out
    }

    fun sanitizeFileName(raw: String, fallback: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._ -]"), "_").trim('_', ' ')
        return cleaned.ifBlank { fallback }
    }

    fun run(
        context: Context,
        vm: DocViewModel,
        format: String,
        onProgress: ((Int, Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Result {
        val settings = vm.settings
        val autoEnhance = settings.autoEnhance
        val pageCount = vm.pages.size
        val pageFormat = PageFormat.fromName(settings.pageFormat, PageFormat.FIT_TO_IMAGE)
        val quality = PdfQualityPreset.fromName(settings.pdfQuality, PdfQualityPreset.HIGH)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = sanitizeFileName(vm.documentTitle, "DocuScan_$ts")

        var pdfUri: Uri? = null
        var shareFile: File? = null
        val jpgUris = mutableListOf<Uri>()

        try {
            if ((format == "both" || format == "pdf") && pageCount > 0) {
                val f = File(context.cacheDir, "$base.pdf")
                f.outputStream().use { out ->
                    PdfExporter.createPdf(
                        pageCount = pageCount,
                        renderPage = { i -> renderPage(vm, i, autoEnhance) },
                        out = out,
                        pageFormat = pageFormat,
                        quality = quality,
                        onProgress = onProgress,
                        isCancelled = isCancelled
                    )
                }
                shareFile = f
                pdfUri = MediaSaver.savePdf(context, f, "$base.pdf")
            }
            if ((format == "both" || format == "jpg") && pageCount > 0) {
                for (i in 0 until pageCount) {
                    if (isCancelled?.invoke() == true) {
                        return Result(pdfUri, jpgUris, shareFile, cancelled = true)
                    }
                    if (format == "jpg") onProgress?.invoke(i + 1, pageCount)
                    var bmp = renderPage(vm, i, autoEnhance) ?: continue
                    try {
                        if (!settings.jpegColor) {
                            val bw = applyFilter(bmp, "bw", 0f, 1f)
                            if (bw !== bmp) {
                                bmp.recycle()
                                bmp = bw
                            }
                        }
                        val name = if (pageCount == 1) "$base.jpg" else String.format(Locale.US, "%s_p%04d.jpg", base, i + 1)
                        MediaSaver.saveJpg(context, bmp, name, settings.jpegQuality)?.let { jpgUris.add(it) }
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }
        } catch (_: InterruptedException) {
            return Result(null, emptyList(), null, cancelled = true)
        }

        // Inbox Mode: mirror the export into the user's chosen folder.
        if (settings.inboxEnabled && settings.inboxUri.isNotBlank()) {
            val tree = Uri.parse(settings.inboxUri)
            pdfUri?.let { pdf ->
                val uriOfFile = MediaSaver.saveToInbox(context, tree, "$base.pdf") {
                    context.contentResolver.openInputStream(pdf)
                }
                if (uriOfFile != null) pdfUri = uriOfFile
            }
            jpgUris.toList().forEach { jpg ->
                runCatching {
                    val bytes = context.contentResolver.openInputStream(jpg)?.readBytes() ?: return@forEach
                    MediaSaver.saveToInbox(context, tree, File(jpg.lastPathSegment ?: "$base.jpg").name) {
                        ByteArrayInputStream(bytes)
                    }
                }
            }
        }

        vm.addHistory(base, pageCount, format, pdfUri, jpgUris)
        return Result(pdfUri, jpgUris, shareFile)
    }

    /** Creates a shareable PDF for the current pages (cache dir), null on failure. */
    fun makePdf(
        context: Context,
        vm: DocViewModel,
        onProgress: ((Int, Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): File? {
        return try {
            val settings = vm.settings
            val autoEnhance = settings.autoEnhance
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val name = sanitizeFileName(vm.documentTitle, "DocuScan_$ts")
            val f = File(context.cacheDir, "${name}_${System.currentTimeMillis()}.pdf")
            f.outputStream().use { out ->
                PdfExporter.createPdf(
                    pageCount = vm.pages.size,
                    renderPage = { i -> renderPage(vm, i, autoEnhance) },
                    out = out,
                    pageFormat = PageFormat.fromName(settings.pageFormat, PageFormat.FIT_TO_IMAGE),
                    quality = PdfQualityPreset.fromName(settings.pdfQuality, PdfQualityPreset.HIGH),
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
            f
        } catch (_: Exception) {
            null
        }
    }
}
