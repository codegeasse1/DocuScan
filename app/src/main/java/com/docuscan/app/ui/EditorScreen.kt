package com.docuscan.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.docuscan.app.DocViewModel
import com.docuscan.app.ScannedPage
import com.docuscan.app.scan.AutoEnhance
import com.docuscan.app.scan.BitmapUtil
import com.docuscan.app.scan.Exporter
import com.docuscan.app.scan.FILTERS
import com.docuscan.app.scan.applyFilter
import com.docuscan.app.util.ShareUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun EditorScreen(vm: DocViewModel, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val page = vm.pages.getOrNull(vm.selectedPage)

    var cropMode by remember { mutableStateOf(false) }
    var cropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var showAdjust by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var exportCurrent by remember { mutableIntStateOf(0) }
    var exportTotal by remember { mutableIntStateOf(0) }
    var exportCancelFlag by remember { mutableStateOf<AtomicBoolean?>(null) }
    var saveMenu by remember { mutableStateOf(false) }
    var jpgOptions by remember { mutableStateOf(false) }
    var addDialog by remember { mutableStateOf(false) }
    var discardDialog by remember { mutableStateOf(false) }
    var renameDialog by remember { mutableStateOf(false) }
    var pageManagerOpen by remember { mutableStateOf(false) }
    var applyToAll by remember { mutableStateOf(false) }
    var comparingOriginal by remember { mutableStateOf(false) }
    var rememberCameraForSession by remember(vm.cameraPreferredForSession) {
        mutableStateOf(vm.cameraPreferredForSession)
    }

    val pagesStripState = rememberLazyListState()

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val bitmaps = withContext(Dispatchers.IO) {
                    uris.mapNotNull { BitmapUtil.loadFromUri(context, it, DocViewModel.MAX_IMPORT_DIM) }
                }
                if (bitmaps.isNotEmpty()) vm.addBitmaps(bitmaps)
                else snackbar.showSnackbar("Couldn't load those images")
            }
        }
    }

    fun openCropForCurrentPage() {
        val cur = vm.pages.getOrNull(vm.selectedPage) ?: return
        scope.launch {
            val full = withContext(Dispatchers.IO) { vm.pageStore.loadRawOrFull(cur.id) }
            if (full != null) {
                cropBitmap = full
                cropMode = true
            }
        }
    }

    LaunchedEffect(vm.screen, vm.autoCropNextPage, page?.id) {
        if (vm.screen == com.docuscan.app.Screen.Editor && vm.autoCropNextPage && page != null) {
            vm.consumeAutoCropNextPage()
            openCropForCurrentPage()
        }
    }

    LaunchedEffect(vm.selectedPage, vm.pages.size) {
        if (vm.selectedPage in vm.pages.indices) {
            runCatching { pagesStripState.animateScrollToItem((vm.selectedPage + 1).coerceAtMost(vm.pages.size)) }
        }
    }

    if (page == null) {
        LaunchedEffect(Unit) { vm.selectTab(com.docuscan.app.Tab.Home) }
        return
    }

    // Load display-resolution bitmap from disk-backed PageStore.
    val srcBitmap by produceState<Bitmap?>(initialValue = null, page.id, page.bitmapRevision) {
        value = withContext(Dispatchers.IO) { vm.pageStore.loadPreview(page.id, 1800) }
    }

    val autoEnhance = vm.settings.autoEnhance
    var filtered by remember(page.id, page.bitmapRevision, page.filterId, page.brightness, page.contrast, autoEnhance) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(srcBitmap, page.filterId, page.brightness, page.contrast, autoEnhance) {
        val src = srcBitmap ?: return@LaunchedEffect
        filtered = withContext(Dispatchers.Default) {
            val base = applyFilter(src, page.filterId, page.brightness, page.contrast)
            if (autoEnhance) AutoEnhance.apply(base) else base
        }
    }

    // Cached mini filter previews for the current page.
    val filterMiniPreviews = remember(page.id, page.bitmapRevision) { mutableStateMapOf<String, Bitmap>() }
    LaunchedEffect(srcBitmap, page.id, page.bitmapRevision) {
        val src = srcBitmap ?: return@LaunchedEffect
        val mini = withContext(Dispatchers.Default) { BitmapUtil.fitMax(src, 110) }
        for (opt in FILTERS) {
            if (!filterMiniPreviews.containsKey(opt.id)) {
                val thumb = withContext(Dispatchers.Default) {
                    applyFilter(mini, opt.id, 0f, 1f)
                }
                filterMiniPreviews[opt.id] = thumb
            }
        }
    }

    var zoom by remember(page.id, page.bitmapRevision) { mutableFloatStateOf(1f) }
    var pan by remember(page.id, page.bitmapRevision) { mutableStateOf(Offset.Zero) }

    fun doExport(format: String) {
        val cancelFlag = AtomicBoolean(false)
        exportCancelFlag = cancelFlag
        exportCurrent = 0
        exportTotal = vm.pages.size
        exporting = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                Exporter.run(
                    context = context,
                    vm = vm,
                    format = format,
                    onProgress = { cur, tot ->
                        exportCurrent = cur
                        exportTotal = tot
                    },
                    isCancelled = { cancelFlag.get() }
                )
            }
            exporting = false
            exportCancelFlag = null
            if (res.cancelled) {
                snackbar.showSnackbar("Export cancelled")
                return@launch
            }
            val where = when (format) {
                "jpg" -> "Pictures/DocuScan"
                else -> "Download/DocuScan"
            }
            val what = when (format) {
                "both" -> "PDF + JPGs"
                "pdf" -> "PDF"
                "jpg" -> "JPGs"
                else -> "Document"
            }
            val inbox = if (vm.settings.inboxEnabled) " + inbox" else ""
            snackbar.showSnackbar("Saved $what to $where$inbox")
            vm.newDoc()
            vm.selectTab(com.docuscan.app.Tab.Documents)
        }
    }

    fun sharePdf() {
        val cancelFlag = AtomicBoolean(false)
        exportCancelFlag = cancelFlag
        exportCurrent = 0
        exportTotal = vm.pages.size
        exporting = true
        scope.launch {
            val f = withContext(Dispatchers.IO) {
                Exporter.makePdf(
                    context = context,
                    vm = vm,
                    onProgress = { cur, tot ->
                        exportCurrent = cur
                        exportTotal = tot
                    },
                    isCancelled = { cancelFlag.get() }
                )
            }
            exporting = false
            exportCancelFlag = null
            if (f != null) ShareUtil.shareFile(context, f, "application/pdf")
        }
    }

    BackHandler(enabled = cropMode) {
        cropMode = false
        cropBitmap = null
    }

    if (cropMode && cropBitmap != null) {
        CropOverlay(
            bitmap = cropBitmap!!,
            initialNormQuad = page.cropQuadNorm,
            onApply = { bmp, quadNorm, rotDeg ->
                vm.replaceSelected(bmp, cropQuadNorm = quadNorm, rawRotDegrees = rotDeg)
                cropMode = false
                cropBitmap = null
            },
            onCancel = {
                cropMode = false
                cropBitmap = null
            }
        )
        return
    }

    if (renameDialog) {
        var draftTitle by remember { mutableStateOf(vm.documentTitle) }
        AlertDialog(
            onDismissRequest = { renameDialog = false },
            title = { Text("Document name") },
            text = {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    singleLine = true,
                    label = { Text("Title") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.updateDocumentTitle(draftTitle.trim().ifBlank { "Scan" })
                    renameDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renameDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (pageManagerOpen) {
        PageManagerDialog(
            vm = vm,
            onDismiss = { pageManagerOpen = false },
            onJump = { idx ->
                vm.selectPage(idx)
                pageManagerOpen = false
            }
        )
    }

    if (addDialog) {
        AlertDialog(
            onDismissRequest = { addDialog = false },
            title = { Text("Add a page") },
            text = {
                Column {
                    Text("Scan another page with the camera, or import images from your gallery.")
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Use camera automatically for this session",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = rememberCameraForSession,
                            onCheckedChange = { rememberCameraForSession = it }
                        )
                    }
                    Text(
                        "Until you close DocuScan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        addDialog = false
                        vm.updateCameraPreferredForSession(rememberCameraForSession)
                        vm.openCamera(fromEditor = true, autoCrop = false)
                    }) {
                        Icon(AppIcons.Camera, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Camera")
                    }
                    TextButton(onClick = {
                        addDialog = false
                        galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }) {
                        Icon(AppIcons.Gallery, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Gallery")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { addDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (discardDialog) {
        AlertDialog(
            onDismissRequest = { discardDialog = false },
            title = { Text("Discard this scan?") },
            text = { Text("All ${vm.pages.size} current page${if (vm.pages.size > 1) "s" else ""} in this draft will be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    discardDialog = false
                    vm.newDoc()
                    vm.selectTab(com.docuscan.app.Tab.Home)
                }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { discardDialog = false }) { Text("Keep editing") }
            }
        )
    }

    if (jpgOptions) {
        JpgOptionsDialog(
            vm = vm,
            onExport = { jpgOptions = false; doExport("jpg") },
            onDismiss = { jpgOptions = false }
        )
    }

    if (exporting) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Exporting document…") },
            text = {
                Column {
                    val tot = exportTotal.coerceAtLeast(1)
                    val prog = (exportCurrent.toFloat() / tot).coerceIn(0f, 1f)
                    Text("Processing page $exportCurrent of $tot")
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { exportCancelFlag?.set(true) }) { Text("Cancel") }
            }
        )
    }

    Column(Modifier.fillMaxSize()) {
        // ===== Top bar =====
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { if (vm.pages.isNotEmpty()) discardDialog = true else vm.selectTab(com.docuscan.app.Tab.Home) }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { renameDialog = true }
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        vm.documentTitle.ifBlank { "Untitled Scan" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = "Rename",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    "Page ${vm.selectedPage + 1} of ${vm.pages.size} · Tap to manage",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { pageManagerOpen = true }
                )
            }
            IconButton(onClick = { sharePdf() }) {
                Icon(Icons.Default.Share, contentDescription = "Share")
            }
            Box {
                IconButton(onClick = { saveMenu = true }) {
                    Icon(Icons.Default.CheckCircle, contentDescription = "Save")
                }
                DropdownMenu(expanded = saveMenu, onDismissRequest = { saveMenu = false }) {
                    DropdownMenuItem(text = { Text("Save PDF + JPG") }, onClick = { saveMenu = false; doExport("both") })
                    DropdownMenuItem(text = { Text("Save as PDF") }, onClick = { saveMenu = false; doExport("pdf") })
                    DropdownMenuItem(text = { Text("Save as JPG") }, onClick = { saveMenu = false; doExport("jpg") })
                    DropdownMenuItem(
                        text = { Text("Save JPG (options…)") },
                        onClick = { saveMenu = false; jpgOptions = true }
                    )
                }
            }
        }

        // ===== Image area (pinch-to-zoom + hold-to-compare) =====
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clipToBounds()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .pointerInput(page.id) {
                    detectTransformGestures { _, panChange, zoomChange, _ ->
                        val nextZoom = (zoom * zoomChange).coerceIn(1f, 5f)
                        zoom = nextZoom
                        pan = if (nextZoom > 1.02f) {
                            Offset(pan.x + panChange.x, pan.y + panChange.y)
                        } else {
                            Offset.Zero
                        }
                    }
                }
                .pointerInput(page.id) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (zoom > 1.1f) {
                                zoom = 1f
                                pan = Offset.Zero
                            } else {
                                zoom = 2.4f
                            }
                        }
                    )
                }
        ) {
            val f = filtered
            val displayBmp = if (comparingOriginal) srcBitmap else (f ?: srcBitmap)
            if (displayBmp != null) {
                Image(
                    bitmap = displayBmp.asImageBitmap(),
                    contentDescription = "Scanned page",
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = pan.x
                            translationY = pan.y
                        },
                    contentScale = ContentScale.Fit
                )
            }
            if (f == null && !comparingOriginal) {
                LinearProgressIndicator(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                )
            }

            // Hold-to-compare Original vs Filtered badge
            if (page.filterId != "original" || page.brightness != 0f || page.contrast != 1f || autoEnhance) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (comparingOriginal) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.55f),
                    contentColor = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    comparingOriginal = true
                                    tryAwaitRelease()
                                    comparingOriginal = false
                                }
                            )
                        }
                ) {
                    Text(
                        if (comparingOriginal) "Original" else "Hold: Compare",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }

        // ===== Bottom control deck (translucent glass) =====
        GlassPanel(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ActionButton("Crop", AppIcons.Crop) { openCropForCurrentPage() }
                ActionButton("Rotate", Icons.Default.Refresh) { vm.rotateSelected() }
                ActionButton("Level", AppIcons.Ocr) {
                    vm.straightenSelected { leveled ->
                        scope.launch {
                            snackbar.showSnackbar(if (leveled) "Page straightened" else "Page is already level")
                        }
                    }
                }
                ActionButton("Split", AppIcons.Gallery) {
                    vm.splitSelectedSpread()
                    scope.launch { snackbar.showSnackbar("Split 2-page spread into Left & Right") }
                }
                ActionButton("Delete", Icons.Default.Delete) { vm.removePage(vm.selectedPage) }
            }

            if (showAdjust) {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Brightness", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = { vm.resetAdjustments(applyToAll) }) { Text("Reset") }
                }
                Slider(
                    value = page.brightness,
                    onValueChange = { vm.setBrightness(it, applyToAll) },
                    valueRange = -1f..1f
                )
                Text("Contrast", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = page.contrast,
                    onValueChange = { vm.setContrast(it, applyToAll) },
                    valueRange = 0.5f..1.6f
                )
            }

            if (vm.pages.size > 1) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Apply filters & adjustments to all ${vm.pages.size} pages",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium
                    )
                    Switch(checked = applyToAll, onCheckedChange = { applyToAll = it })
                }
            }
        }

        // ===== Filters with live mini thumbnails =====
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item {
                FilterChip(
                    selected = showAdjust,
                    onClick = { showAdjust = !showAdjust },
                    label = { Text("Adjust") },
                    leadingIcon = {
                        Icon(
                            AppIcons.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
            }
            itemsIndexed(FILTERS) { _, f ->
                val selected = page.filterId == f.id
                val previewThumb = filterMiniPreviews[f.id]
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { vm.setFilter(f.id, applyToAll) }
                        .padding(2.dp)
                ) {
                    Box(
                        Modifier
                            .size(width = 52.dp, height = 60.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border(
                                width = if (selected) 2.5.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                shape = RoundedCornerShape(8.dp)
                            )
                    ) {
                        if (previewThumb != null) {
                            Image(
                                bitmap = previewThumb.asImageBitmap(),
                                contentDescription = f.label,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        f.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }

        // ===== Pages strip (disk-backed lazy thumbnails) =====
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                onClick = { pageManagerOpen = true },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
            ) {
                Text(
                    "Pages (${vm.pages.size}) ▾",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = {
                    if (vm.selectedPage > 0) {
                        vm.movePage(vm.selectedPage, -1)
                    } else {
                        scope.launch {
                            snackbar.showSnackbar(
                                if (vm.pages.size <= 1) "Add more pages to reorder them"
                                else "This is already the first page"
                            )
                        }
                    }
                }
            ) {
                Icon(Icons.Default.KeyboardArrowLeft, contentDescription = "Move page left")
            }
            IconButton(
                onClick = {
                    if (vm.selectedPage < vm.pages.size - 1) {
                        vm.movePage(vm.selectedPage, 1)
                    } else {
                        scope.launch {
                            snackbar.showSnackbar(
                                if (vm.pages.size <= 1) "Add more pages to reorder them"
                                else "This is already the last page"
                            )
                        }
                    }
                }
            ) {
                Icon(Icons.Default.KeyboardArrowRight, contentDescription = "Move page right")
            }
            IconButton(onClick = { vm.removePage(vm.selectedPage) }, enabled = vm.pages.isNotEmpty()) {
                Icon(Icons.Default.Delete, contentDescription = "Delete page", tint = MaterialTheme.colorScheme.error)
            }
        }

        LazyRow(
            state = pagesStripState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                AddPageTile {
                    if (vm.cameraPreferredForSession) {
                        vm.openCamera(fromEditor = true, autoCrop = false)
                    } else {
                        addDialog = true
                    }
                }
            }
            itemsIndexed(vm.pages, key = { _, p -> p.id }) { index, p ->
                val selected = index == vm.selectedPage
                PageStripTile(
                    vm = vm,
                    page = p,
                    index = index,
                    selected = selected,
                    onClick = { vm.selectPage(index) }
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun PageStripTile(
    vm: DocViewModel,
    page: ScannedPage,
    index: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    val thumb by produceState<Bitmap?>(initialValue = null, page.id, page.bitmapRevision) {
        value = withContext(Dispatchers.IO) { vm.pageStore.loadThumb(page.id) }
    }
    Box(
        Modifier
            .size(68.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb!!.asImageBitmap(),
                contentDescription = "Page ${index + 1}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
        Text(
            "${index + 1}",
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(topStart = 8.dp))
                .padding(horizontal = 6.dp, vertical = 1.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun PageManagerDialog(
    vm: DocViewModel,
    onDismiss: () -> Unit,
    onJump: (Int) -> Unit
) {
    var jumpText by remember { mutableStateOf("") }
    var selectMode by remember { mutableStateOf(false) }
    val selectedSet = remember { mutableStateMapOf<Int, Boolean>() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.86f),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "All Pages (${vm.pages.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Row {
                        TextButton(onClick = { vm.reversePageOrder() }) { Text("Reverse") }
                        TextButton(onClick = {
                            selectMode = !selectMode
                            if (!selectMode) selectedSet.clear()
                        }) { Text(if (selectMode) "Done" else "Select") }
                    }
                }

                // Instant jump-to-page bar for huge 1,000–10,000 page books
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = jumpText,
                        onValueChange = { jumpText = it.filter(Char::isDigit) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        label = { Text("Jump to page (1–${vm.pages.size})") },
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val target = jumpText.toIntOrNull()
                            if (target != null && target in 1..vm.pages.size) {
                                onJump(target - 1)
                            }
                        },
                        enabled = (jumpText.toIntOrNull() ?: 0) in 1..vm.pages.size
                    ) { Text("Go") }
                }

                if (selectMode && selectedSet.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${selectedSet.size} selected", style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = {
                            vm.removePages(selectedSet.keys.toSet())
                            selectedSet.clear()
                            selectMode = false
                            if (vm.pages.isEmpty()) onDismiss()
                        }) {
                            Text("Delete selected", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(vm.pages, key = { _, p -> p.id }) { idx, p ->
                        val isPicked = selectedSet[idx] == true
                        val isCurrent = idx == vm.selectedPage
                        val thumb by produceState<Bitmap?>(initialValue = null, p.id, p.bitmapRevision) {
                            value = withContext(Dispatchers.IO) { vm.pageStore.loadThumb(p.id) }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(0.75f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .border(
                                    width = if (isPicked || isCurrent) 2.5.dp else 1.dp,
                                    color = when {
                                        isPicked -> MaterialTheme.colorScheme.error
                                        isCurrent -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    if (selectMode) {
                                        if (isPicked) selectedSet.remove(idx) else selectedSet[idx] = true
                                    } else {
                                        onJump(idx)
                                    }
                                }
                        ) {
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb!!.asImageBitmap(),
                                    contentDescription = "Page ${idx + 1}",
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop
                                )
                            }
                            if (isPicked) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(4.dp)
                                        .size(22.dp)
                                        .background(MaterialTheme.colorScheme.error, RoundedCornerShape(11.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                                }
                            }
                            Text(
                                "${idx + 1}",
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(topStart = 8.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
            }
        }
    }
}

@Composable
private fun ActionButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = Color.Transparent,
        contentColor = LocalContentColor.current
    ) {
        Row(
            Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun AddPageTile(onClick: () -> Unit) {
    Box(
        Modifier
            .size(68.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text("Add", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun JpgOptionsDialog(vm: DocViewModel, onExport: () -> Unit, onDismiss: () -> Unit) {
    val s = vm.settings
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("JPG export options") },
        text = {
            Column {
                Text("Quality", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = s.jpegQuality.toFloat(),
                    onValueChange = { vm.updateSettings(s.copy(jpegQuality = it.toInt())) },
                    valueRange = 90f..100f
                )
                Text(
                    "${s.jpegQuality}% — 100% keeps maximum quality",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row {
                    FilterChip(
                        selected = s.jpegColor,
                        onClick = { vm.updateSettings(s.copy(jpegColor = true)) },
                        label = { Text("Color") }
                    )
                    Spacer(Modifier.width(8.dp))
                    FilterChip(
                        selected = !s.jpegColor,
                        onClick = { vm.updateSettings(s.copy(jpegColor = false)) },
                        label = { Text("Black & white") }
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onExport) { Text("Export") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
