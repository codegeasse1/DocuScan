package com.docuscan.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.docuscan.app.BuildConfig
import com.docuscan.app.DocViewModel
import com.docuscan.app.data.AppSettings
import com.docuscan.app.scan.FILTERS
import com.docuscan.app.update.UpdateChecker
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(vm: DocViewModel, snackbar: SnackbarHostState) {
    val s = vm.settings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val inboxLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
            }
            vm.updateSettings(vm.settings.copy(inboxUri = uri.toString(), inboxEnabled = true))
            scope.launch { snackbar.showSnackbar("Inbox folder set") }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        SectionTitle("Default filter for new pages")
        Text(
            "Applied to every new page. You can still change it per page in the editor.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(FILTERS) { f ->
                FilterChip(
                    selected = s.defaultFilter == f.id,
                    onClick = { vm.updateSettings(s.copy(defaultFilter = f.id)) },
                    label = { Text(f.label) }
                )
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Camera & Book Scanning")
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Auto-crop & straighten on capture", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Automatically detects page corners, flattens perspective, and straightens text right after shutter.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = s.autoCropOnCapture,
                onCheckedChange = { vm.updateSettings(s.copy(autoCropOnCapture = it)) }
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Auto-capture when steady", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Automatically takes a photo when the document stays steady inside the frame.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = s.autoCapture,
                onCheckedChange = { vm.updateSettings(s.copy(autoCapture = it)) }
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("2-page book spread split by default", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Splits landscape two-page book photos down the center gutter into two separate pages.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = s.bookSplitMode,
                onCheckedChange = { vm.updateSettings(s.copy(bookSplitMode = it)) }
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Auto-enhance")
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Automatically brighten and level every page",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Runs on-device with a fast levels stretch, so pages look cleaner as you edit and are enhanced when exported. No measurable impact on speed or battery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Switch(
                checked = s.autoEnhance,
                onCheckedChange = { vm.updateSettings(s.copy(autoEnhance = it)) }
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Export format")
        RadioRow(
            label = "PDF + JPG",
            hint = "Best of both worlds",
            selected = s.format == "both",
            onClick = { vm.updateSettings(s.copy(format = "both")) }
        )
        RadioRow(
            label = "PDF only",
            hint = "Single multi-page file",
            selected = s.format == "pdf",
            onClick = { vm.updateSettings(s.copy(format = "pdf")) }
        )
        RadioRow(
            label = "JPG only",
            hint = "One image per page",
            selected = s.format == "jpg",
            onClick = { vm.updateSettings(s.copy(format = "jpg")) }
        )

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("JPEG export")
        Text(
            "Quality: ${s.jpegQuality}% — 100% keeps maximum quality",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = s.jpegQuality.toFloat(),
            onValueChange = { vm.updateSettings(s.copy(jpegQuality = it.toInt())) },
            valueRange = 90f..100f
        )
        Row(Modifier.padding(bottom = 6.dp)) {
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

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("PDF export")
        Text(
            "Page format — Fit to image matches each page's own aspect ratio (no letterboxing).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(com.docuscan.app.data.PageFormat.entries) { f ->
                FilterChip(
                    selected = s.pageFormat == f.name,
                    onClick = { vm.updateSettings(s.copy(pageFormat = f.name)) },
                    label = { Text(f.label) }
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Quality preset — higher DPI = sharper text, larger file.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        com.docuscan.app.data.PdfQualityPreset.entries.forEach { q ->
            RadioRow(
                label = q.label,
                hint = "${q.targetDpi} dpi${if (q.forceGrayscale) ", grayscale" else ""}",
                selected = s.pdfQuality == q.name,
                onClick = { vm.updateSettings(s.copy(pdfQuality = q.name)) }
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Inbox Mode")
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Automatically save every export to a folder you choose",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (s.inboxEnabled && s.inboxUri.isNotBlank()) {
                    Text(
                        "Folder set",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            Switch(
                checked = s.inboxEnabled,
                onCheckedChange = { on ->
                    if (on && s.inboxUri.isBlank()) {
                        inboxLauncher.launch(null)
                    } else {
                        vm.updateSettings(s.copy(inboxEnabled = on))
                    }
                }
            )
        }
        if (s.inboxEnabled && s.inboxUri.isNotBlank()) {
            OutlinedButton(onClick = { inboxLauncher.launch(null) }) {
                Text("Change folder")
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Accessibility Mode")
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Spoken feedback and haptics; use the volume buttons as the shutter in the camera.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = s.accessibilityEnabled,
                onCheckedChange = { vm.updateSettings(s.copy(accessibilityEnabled = it)) }
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Appearance")
        RadioRow(
            label = "System",
            hint = "Follow device theme",
            selected = s.theme == "system",
            onClick = { vm.updateSettings(s.copy(theme = "system")) }
        )
        RadioRow(
            label = "Light",
            hint = "Always light",
            selected = s.theme == "light",
            onClick = { vm.updateSettings(s.copy(theme = "light")) }
        )
        RadioRow(
            label = "Dark",
            hint = "Always dark",
            selected = s.theme == "dark",
            onClick = { vm.updateSettings(s.copy(theme = "dark")) }
        )

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("Updates")
        Text(
            "DocuScan checks GitHub Releases for new versions when it starts.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (vm.noUpdateFound) {
            Text(
                "You're on the latest version.",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        val availableUpdate = vm.latestUpdate
        if (availableUpdate != null) {
            Button(onClick = { vm.openUpdateDialog() }) {
                Text("Update to ${availableUpdate.versionName}")
            }
        } else {
            OutlinedButton(
                onClick = {
                    if (!vm.updateChecking) {
                        vm.beginUpdateCheck(manual = true)
                        scope.launch {
                            vm.finishUpdateCheck(
                                runCatching { UpdateChecker.check() }.getOrNull(),
                                manual = true
                            )
                        }
                    }
                },
                enabled = !vm.updateChecking
            ) {
                Text(if (vm.updateChecking) "Checking…" else "Check for updates")
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SectionTitle("About")
        Row(Modifier.padding(vertical = 6.dp)) {
            Text("Version", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(BuildConfig.VERSION_NAME, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "DocuScan is a local-first document scanner: all scanning, filtering and export happens on your device. " +
                "Your documents stay yours.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(vertical = 4.dp)
    )
}

@Composable
private fun RadioRow(label: String, hint: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
