package com.docuscan.app

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.docuscan.app.data.AppSettings
import com.docuscan.app.data.DocRecord
import com.docuscan.app.data.HistoryStore
import com.docuscan.app.data.PageStore
import com.docuscan.app.data.PersistedPageMeta
import com.docuscan.app.data.PersistedSession
import com.docuscan.app.scan.BitmapUtil
import com.docuscan.app.scan.Cleanup
import com.docuscan.app.scan.WarpTarget
import com.docuscan.app.update.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

sealed class Screen {
    object Tabs : Screen()
    object Camera : Screen()
    object Editor : Screen()
}

enum class Tab { Home, Documents, Settings }

/**
 * Lightweight metadata for a page in the active document.
 * Actual pixel data lives on disk in [PageStore] with bounded LRU caches,
 * allowing 10,000+ page book sessions without running out of memory.
 */
data class ScannedPage(
    val id: Long,
    val width: Int,
    val height: Int,
    val filterId: String = "original",
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val bitmapRevision: Int = 0,
    val cropQuadNorm: List<Float>? = null
)

class DocViewModel(app: Application) : AndroidViewModel(app) {

    private val context get() = getApplication<Application>()
    private val store = HistoryStore(context)
    val pageStore = PageStore(context)
    private val idCounter = AtomicLong(System.currentTimeMillis())

    companion object {
        /** Longest edge kept per page on disk (up to ~12 MP preserved in full). */
        const val MAX_IMPORT_DIM = 4096
    }

    var tab by mutableStateOf(Tab.Home)
        private set
    var screen by mutableStateOf<Screen>(Screen.Tabs)
        private set

    val pages = mutableStateListOf<ScannedPage>()
    var selectedPage by mutableIntStateOf(0)
        private set

    var documentTitle by mutableStateOf("")
        private set

    var settings by mutableStateOf(AppSettings.load(context))
        private set

    var docs by mutableStateOf<List<DocRecord>>(emptyList())
        private set

    /** When the camera is opened from the editor, returning lands back in the editor. */
    var returnToEditor by mutableStateOf(false)
        private set

    /** Camera preference that lasts only while this app process is alive. */
    var cameraPreferredForSession by mutableStateOf(false)
        private set

    /** The next captured camera page should open directly in the crop editor. */
    var autoCropNextPage by mutableStateOf(false)
        private set

    /** Update-check state, driven by the UI. */
    var latestUpdate by mutableStateOf<UpdateInfo?>(null)
        private set
    var updateChecking by mutableStateOf(false)
        private set
    var updateChecked by mutableStateOf(false)
        private set
    var showUpdateDialog by mutableStateOf(false)
        private set
    var noUpdateFound by mutableStateOf(false)
        private set

    /** Background camera batch-processing counter. */
    var pendingCaptureJobs by mutableIntStateOf(0)
        private set

    private var saveSessionJob: Job? = null
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val captureDispatcher = captureExecutor.asCoroutineDispatcher()

    override fun onCleared() {
        super.onCleared()
        captureExecutor.shutdown()
    }

    init {
        docs = store.load()
        val restored = pageStore.loadSession()
        if (restored != null && restored.pages.isNotEmpty()) {
            documentTitle = restored.title
            for (p in restored.pages) {
                pages.add(
                    ScannedPage(
                        id = p.id,
                        width = p.width,
                        height = p.height,
                        filterId = p.filterId,
                        brightness = p.brightness,
                        contrast = p.contrast
                    )
                )
            }
            selectedPage = restored.selectedPage.coerceIn(0, pages.size - 1)
        }
    }

    private fun ensureDocumentTitle() {
        if (documentTitle.isBlank()) {
            val ts = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
            documentTitle = "Scan $ts"
        }
    }

    fun updateDocumentTitle(title: String) {
        documentTitle = title
        scheduleSessionSave()
    }

    private fun scheduleSessionSave() {
        saveSessionJob?.cancel()
        val snapshotPages = pages.map {
            PersistedPageMeta(it.id, it.width, it.height, it.filterId, it.brightness, it.contrast)
        }
        val snapshotTitle = documentTitle
        val snapshotSel = selectedPage
        saveSessionJob = viewModelScope.launch(Dispatchers.IO) {
            delay(250)
            if (snapshotPages.isNotEmpty()) {
                pageStore.saveSession(PersistedSession(snapshotTitle, snapshotSel, snapshotPages))
            }
        }
    }

    fun selectTab(t: Tab) {
        tab = t
        screen = Screen.Tabs
    }

    fun openEditor() {
        if (pages.isNotEmpty()) {
            screen = Screen.Editor
        }
    }

    fun openCamera(fromEditor: Boolean, autoCrop: Boolean = false) {
        returnToEditor = fromEditor
        autoCropNextPage = autoCrop
        screen = Screen.Camera
    }

    fun updateCameraPreferredForSession(enabled: Boolean) {
        cameraPreferredForSession = enabled
    }

    fun consumeAutoCropNextPage() {
        autoCropNextPage = false
    }

    fun closeCamera() {
        screen = if (returnToEditor || pages.isNotEmpty()) Screen.Editor else Screen.Tabs
    }

    /**
     * Adds a decoded Bitmap on a background-safe path (saves to disk workspace).
     * When [openEditor] is true, switches to Editor immediately.
     */
    fun addBitmap(raw: Bitmap, openEditor: Boolean = true) = addBitmaps(listOf(raw), openEditor)

    fun addBitmaps(bitmaps: List<Bitmap>, openEditor: Boolean = true) {
        if (bitmaps.isEmpty()) return
        ensureDocumentTitle()
        viewModelScope.launch {
            val newPages = withContext(Dispatchers.IO) {
                bitmaps.map { raw ->
                    val b = BitmapUtil.fitMax(raw, MAX_IMPORT_DIM)
                    if (b !== raw) raw.recycle()
                    val id = idCounter.incrementAndGet()
                    val (w, h) = pageStore.savePageBitmap(id, b)
                    ScannedPage(id, w, h, settings.defaultFilter)
                }
            }
            pages.addAll(newPages)
            selectedPage = pages.size - 1
            if (openEditor) screen = Screen.Editor
            scheduleSessionSave()
        }
    }

    /**
     * Appends a single bitmap synchronously inside an already-off-main-thread importer
     * (e.g., streaming PDF import of hundreds/thousands of pages).
     */
    fun addImportedPageSync(raw: Bitmap): ScannedPage {
        val b = BitmapUtil.fitMax(raw, MAX_IMPORT_DIM)
        val id = idCounter.incrementAndGet()
        val (w, h) = pageStore.savePageBitmap(id, b)
        if (b !== raw && !b.isRecycled) b.recycle()
        return ScannedPage(id, w, h, settings.defaultFilter)
    }

    fun commitImportedPages(newPages: List<ScannedPage>, openEditor: Boolean = true) {
        if (newPages.isEmpty()) return
        ensureDocumentTitle()
        pages.addAll(newPages)
        selectedPage = pages.size - 1
        if (openEditor) screen = Screen.Editor
        scheduleSessionSave()
    }

    /**
     * Processes camera capture bytes off the UI thread: rotates, optionally auto-crops &
     * straightens, optionally splits a 2-page book spread, and persists to disk.
     * Supports continuous batch book scanning at high speed without blocking the shutter!
     */
    fun enqueueCameraCapture(
        bytes: ByteArray,
        rotationDeg: Int,
        autoCrop: Boolean,
        splitSpread: Boolean,
        batchMode: Boolean
    ) {
        ensureDocumentTitle()
        pendingCaptureJobs++
        viewModelScope.launch {
            val added = withContext(captureDispatcher) {
                val decoded = BitmapUtil.decodeBytes(bytes, MAX_IMPORT_DIM) ?: return@withContext emptyList()
                var work = if (rotationDeg != 0) {
                    val r = BitmapUtil.rotate(decoded, rotationDeg)
                    if (r !== decoded) decoded.recycle()
                    r
                } else {
                    decoded
                }

                var autoQuadNorm: List<Float>? = null
                var rawSavedId: Long? = null
                val preassignedId = idCounter.incrementAndGet()

                if (autoCrop) {
                    val corners = runCatching { Cleanup.detectCorners(work) }.getOrNull()
                    if (corners != null && corners.size == 4) {
                        if (!splitSpread && pages.size < 120) {
                            pageStore.saveRawBitmap(preassignedId, work)
                            rawSavedId = preassignedId
                        }
                        val wF = work.width.toFloat().coerceAtLeast(1f)
                        val hF = work.height.toFloat().coerceAtLeast(1f)
                        autoQuadNorm = corners.flatMap { listOf((it.x / wF).coerceIn(0f, 1f), (it.y / hF).coerceIn(0f, 1f)) }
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

                val results = mutableListOf<ScannedPage>()
                if (splitSpread && work.width > work.height * 1.05f) {
                    val (left, right) = BitmapUtil.splitBookSpread(work)
                    work.recycle()
                    val idL = idCounter.incrementAndGet()
                    val (wL, hL) = pageStore.savePageBitmap(idL, left)
                    results.add(ScannedPage(idL, wL, hL, settings.defaultFilter))
                    val idR = idCounter.incrementAndGet()
                    val (wR, hR) = pageStore.savePageBitmap(idR, right)
                    results.add(ScannedPage(idR, wR, hR, settings.defaultFilter))
                } else {
                    val id = rawSavedId ?: preassignedId
                    val (w, h) = pageStore.savePageBitmap(id, work)
                    results.add(ScannedPage(id, w, h, settings.defaultFilter, cropQuadNorm = autoQuadNorm))
                }
                results
            }

            pendingCaptureJobs = (pendingCaptureJobs - 1).coerceAtLeast(0)
            if (added.isNotEmpty()) {
                pages.addAll(added)
                selectedPage = pages.size - 1
                if (!batchMode) {
                    screen = Screen.Editor
                }
                scheduleSessionSave()
            }
        }
    }

    fun replaceSelected(bmp: Bitmap, cropQuadNorm: List<Float>? = null, rawRotDegrees: Int = 0) {
        val i = selectedPage
        if (i !in pages.indices) return
        val old = pages[i]
        if (cropQuadNorm != null && pages.size < 120) {
            pageStore.preserveCurrentAsRawIfMissing(old.id)
            if (rawRotDegrees % 360 != 0) {
                pageStore.rotateRawIfPresent(old.id, rawRotDegrees)
            }
        }
        val (w, h) = pageStore.savePageBitmap(old.id, bmp)
        pages[i] = old.copy(
            width = w,
            height = h,
            bitmapRevision = old.bitmapRevision + 1,
            cropQuadNorm = cropQuadNorm ?: old.cropQuadNorm
        )
        scheduleSessionSave()
    }

    fun selectPage(i: Int) {
        if (i in pages.indices) {
            selectedPage = i
            scheduleSessionSave()
        }
    }

    /** Removes a page; removing the last page clears the document. */
    fun removePage(i: Int) {
        if (i !in pages.indices) return
        val removed = pages.removeAt(i)
        pageStore.deletePage(removed.id)
        if (pages.isEmpty()) {
            selectedPage = 0
            documentTitle = ""
            pageStore.clearAll()
        } else {
            selectedPage = selectedPage.coerceAtMost(pages.size - 1).coerceAtLeast(0)
            scheduleSessionSave()
        }
    }

    fun removePages(indices: Set<Int>) {
        if (indices.isEmpty()) return
        val sortedDesc = indices.filter { it in pages.indices }.sortedDescending()
        for (idx in sortedDesc) {
            val removed = pages.removeAt(idx)
            pageStore.deletePage(removed.id)
        }
        if (pages.isEmpty()) {
            selectedPage = 0
            documentTitle = ""
            pageStore.clearAll()
        } else {
            selectedPage = selectedPage.coerceIn(0, pages.size - 1)
            scheduleSessionSave()
        }
    }

    fun movePage(i: Int, dir: Int) {
        val j = i + dir
        if (i in pages.indices && j in pages.indices) {
            val tmp = pages[i]
            pages[i] = pages[j]
            pages[j] = tmp
            selectedPage = j
            scheduleSessionSave()
        }
    }

    fun movePageTo(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in pages.indices || toIndex !in pages.indices || fromIndex == toIndex) return
        val item = pages.removeAt(fromIndex)
        pages.add(toIndex, item)
        selectedPage = toIndex
        scheduleSessionSave()
    }

    fun reversePageOrder() {
        if (pages.size < 2) return
        val reversed = pages.reversed()
        pages.clear()
        pages.addAll(reversed)
        selectedPage = (pages.size - 1 - selectedPage).coerceIn(0, pages.size - 1)
        scheduleSessionSave()
    }

    fun rotateSelected() {
        val i = selectedPage
        if (i !in pages.indices) return
        val p = pages[i]
        viewModelScope.launch {
            val rotated = withContext(Dispatchers.Default) {
                pageStore.rotateRawIfPresent(p.id, 90)
                val full = pageStore.loadFull(p.id) ?: return@withContext null
                BitmapUtil.rotate90(full)
            } ?: return@launch
            if (selectedPage == i && pages.getOrNull(i)?.id == p.id) {
                val rotQuad = p.cropQuadNorm?.takeIf { it.size == 8 }?.let { q ->
                    listOf(
                        1f - q[7], q[6],
                        1f - q[1], q[0],
                        1f - q[3], q[2],
                        1f - q[5], q[4]
                    )
                }
                replaceSelected(rotated, cropQuadNorm = rotQuad)
            }
        }
    }

    fun straightenSelected(onResult: (Boolean) -> Unit = {}) {
        val i = selectedPage
        if (i !in pages.indices) return
        val p = pages[i]
        viewModelScope.launch {
            val straightened = withContext(Dispatchers.Default) {
                val full = pageStore.loadFull(p.id) ?: return@withContext null
                val out = Cleanup.autoStraighten(full)
                if (out === full) null else out
            }
            if (straightened != null && selectedPage == i && pages.getOrNull(i)?.id == p.id) {
                replaceSelected(straightened)
                onResult(true)
            } else {
                onResult(false)
            }
        }
    }

    fun splitSelectedSpread() {
        val i = selectedPage
        if (i !in pages.indices) return
        val p = pages[i]
        viewModelScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val full = pageStore.loadFull(p.id) ?: return@withContext null
                if (full.width < 16 || full.height < 16) return@withContext null
                pageStore.deleteRaw(p.id)
                val (left, right) = BitmapUtil.splitBookSpread(full)
                val (wL, hL) = pageStore.savePageBitmap(p.id, left)
                val rightId = idCounter.incrementAndGet()
                val (wR, hR) = pageStore.savePageBitmap(rightId, right)
                Triple(wL to hL, rightId, wR to hR)
            } ?: return@launch
            if (pages.getOrNull(i)?.id == p.id) {
                val (dimsL, rightId, dimsR) = pair
                pages[i] = p.copy(width = dimsL.first, height = dimsL.second, bitmapRevision = p.bitmapRevision + 1)
                pages.add(
                    i + 1,
                    ScannedPage(rightId, dimsR.first, dimsR.second, p.filterId, p.brightness, p.contrast)
                )
                scheduleSessionSave()
            }
        }
    }

    /** [all] = true applies the change to every page (batch mode), else just the selected page. */
    fun setFilter(f: String, all: Boolean = false) {
        if (all) {
            for (i in pages.indices) pages[i] = pages[i].copy(filterId = f)
        } else {
            val i = selectedPage
            if (i in pages.indices) pages[i] = pages[i].copy(filterId = f)
        }
        scheduleSessionSave()
    }

    fun setBrightness(v: Float, all: Boolean = false) {
        if (all) {
            for (i in pages.indices) pages[i] = pages[i].copy(brightness = v)
        } else {
            val i = selectedPage
            if (i in pages.indices) pages[i] = pages[i].copy(brightness = v)
        }
        scheduleSessionSave()
    }

    fun setContrast(v: Float, all: Boolean = false) {
        if (all) {
            for (i in pages.indices) pages[i] = pages[i].copy(contrast = v)
        } else {
            val i = selectedPage
            if (i in pages.indices) pages[i] = pages[i].copy(contrast = v)
        }
        scheduleSessionSave()
    }

    fun resetAdjustments(all: Boolean = false) {
        if (all) {
            for (i in pages.indices) pages[i] = pages[i].copy(brightness = 0f, contrast = 1f)
        } else {
            val i = selectedPage
            if (i in pages.indices) pages[i] = pages[i].copy(brightness = 0f, contrast = 1f)
        }
        scheduleSessionSave()
    }

    fun updateSettings(s: AppSettings) {
        settings = s
        s.save(context)
    }

    fun addHistory(
        title: String,
        pageCount: Int,
        format: String,
        pdfUri: Uri?,
        jpgUris: List<Uri>,
        searchText: String = ""
    ) {
        val rec = DocRecord(
            idCounter.incrementAndGet(),
            title,
            System.currentTimeMillis(),
            pageCount,
            format,
            pdfUri?.toString(),
            jpgUris.map { it.toString() },
            searchText
        )
        store.add(rec)
        docs = store.load()
    }

    fun renameDoc(id: Long, newTitle: String) {
        store.rename(id, newTitle)
        docs = store.load()
    }

    fun deleteDoc(id: Long) {
        val rec = docs.firstOrNull { it.id == id }
        store.delete(id)
        docs = store.load()
        if (rec != null) {
            val resolver = context.contentResolver
            rec.pdfUri?.let { runCatching { resolver.delete(Uri.parse(it), null, null) } }
            rec.jpgUris.forEach { runCatching { resolver.delete(Uri.parse(it), null, null) } }
        }
    }

    fun refreshDocs() {
        docs = store.load()
    }

    fun newDoc() {
        saveSessionJob?.cancel()
        pages.clear()
        selectedPage = 0
        documentTitle = ""
        pageStore.clearAll()
    }

    fun beginUpdateCheck(manual: Boolean) {
        updateChecking = true
        if (manual) noUpdateFound = false
    }

    fun finishUpdateCheck(info: UpdateInfo?, manual: Boolean) {
        updateChecking = false
        updateChecked = true
        latestUpdate = info
        if (info != null) {
            showUpdateDialog = true
        } else if (manual) {
            noUpdateFound = true
        }
    }

    fun openUpdateDialog() {
        if (latestUpdate != null) showUpdateDialog = true
    }

    fun dismissUpdateDialog() {
        showUpdateDialog = false
    }
}
