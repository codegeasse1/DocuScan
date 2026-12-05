package com.docuscan.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.docuscan.app.DocViewModel
import com.docuscan.app.ScannedPage
import com.docuscan.app.Tab
import com.docuscan.app.data.DocRecord
import com.docuscan.app.scan.BitmapUtil
import com.docuscan.app.scan.PdfImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun HomeScreen(vm: DocViewModel, snackbar: SnackbarHostState) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var importingPdf by remember { mutableStateOf(false) }
    var importCur by remember { mutableIntStateOf(0) }
    var importTot by remember { mutableIntStateOf(0) }
    var importCancel by remember { mutableStateOf<AtomicBoolean?>(null) }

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

    val pdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val cancelFlag = AtomicBoolean(false)
            importCancel = cancelFlag
            importCur = 0
            importTot = 0
            importingPdf = true
            scope.launch {
                val importedPages = withContext(Dispatchers.IO) {
                    val list = mutableListOf<ScannedPage>()
                    PdfImport.renderStreaming(
                        context = context,
                        uri = uri,
                        onPage = { bmp -> list.add(vm.addImportedPageSync(bmp)) },
                        onProgress = { cur, tot ->
                            importCur = cur
                            importTot = tot
                        },
                        isCancelled = { cancelFlag.get() }
                    )
                    list
                }
                importingPdf = false
                importCancel = null
                if (importedPages.isNotEmpty()) {
                    snackbar.showSnackbar("Imported ${importedPages.size} page${if (importedPages.size > 1) "s" else ""} from PDF")
                    vm.commitImportedPages(importedPages)
                } else {
                    snackbar.showSnackbar("Couldn't read that PDF")
                }
            }
        }
    }

    LaunchedEffect(Unit) { vm.refreshDocs() }

    if (importingPdf) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Importing PDF…") },
            text = {
                Column {
                    val tot = importTot.coerceAtLeast(1)
                    val prog = if (importTot > 0) (importCur.toFloat() / tot).coerceIn(0f, 1f) else 0f
                    Text(if (importTot > 0) "Page $importCur of $importTot" else "Opening PDF…")
                    Spacer(Modifier.height(10.dp))
                    if (importTot > 0) {
                        LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { importCancel?.set(true) }) { Text("Cancel") }
            }
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    AppIcons.Crop,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(26.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text("DocuScan", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Pro document & book scanner",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (vm.pages.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            vm.documentTitle.ifBlank { "Active Scan" },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            "${vm.pages.size} page${if (vm.pages.size > 1) "s" else ""} ready in draft",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
                    }
                    TextButton(onClick = { vm.newDoc() }) { Text("Discard") }
                    Button(onClick = { vm.openEditor() }) { Text("Resume") }
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        HeroCard(
            onSingleScan = {
                vm.updateSettings(vm.settings.copy(batchScanDefault = false))
                vm.openCamera(fromEditor = false)
            },
            onBookBatchScan = {
                vm.updateSettings(vm.settings.copy(batchScanDefault = true))
                vm.openCamera(fromEditor = false)
            },
            onGallery = {
                galleryLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
        )

        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.Center
        ) {
            OutlinedButton(onClick = { pdfLauncher.launch(arrayOf("application/pdf")) }) {
                Icon(AppIcons.Gallery, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Import PDF")
            }
        }

        Spacer(Modifier.height(22.dp))

        if (vm.docs.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Recent", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { vm.selectTab(Tab.Documents) }) {
                    Text("View all")
                }
            }
            Spacer(Modifier.height(4.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(vm.docs.take(6), key = { it.id }) { doc ->
                    RecentDocCard(doc) { vm.selectTab(Tab.Documents) }
                }
            }
            Spacer(Modifier.height(22.dp))
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(16.dp)
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "Live edge tracking, sub-pixel perspective straightening, shadow-removing scanner filters " +
                        "(Natural, Enhanced, Clean Text, Sauvola B&W), 2-page book split, and streaming PDF export for 10,000+ pages.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun HeroCard(
    onSingleScan: () -> Unit,
    onBookBatchScan: () -> Unit,
    onGallery: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.verticalGradient(
                    listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primaryContainer)
                )
            )
            .padding(20.dp)
    ) {
        Text(
            "Scan a document",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onPrimary,
            fontWeight = FontWeight.Bold
        )
        Text(
            "Auto-crop • Perspective flatten • Photocopier filters • PDF/JPG",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onSingleScan,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.22f),
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(AppIcons.Camera, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Single", maxLines = 1, softWrap = false)
            }
            Button(
                onClick = onBookBatchScan,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.22f),
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(AppIcons.Ocr, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Batch Book", maxLines = 1, softWrap = false)
            }
            Button(
                onClick = onGallery,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.22f),
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(AppIcons.Gallery, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Gallery", maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun RecentDocCard(doc: DocRecord, onClick: () -> Unit) {
    val fmt = rememberFormat()
    Card(
        modifier = Modifier
            .width(140.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(96.dp)
            ) {
                RemoteBitmap(doc.jpgUris.firstOrNull(), Modifier.fillMaxSize(), maxDim = 400)
            }
            Column(Modifier.padding(8.dp)) {
                Text(
                    doc.title,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1
                )
                Text(
                    fmt.format(Date(doc.timestamp)) + " • " + doc.pageCount + "p",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun rememberFormat(): SimpleDateFormat {
    return remember { SimpleDateFormat("MMM d", Locale.US) }
}
