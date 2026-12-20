package io.github.dzarda7.espflasher

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun FirmwareLibraryScreen(vm: FlasherViewModel) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = vm.library
    var entries by remember { mutableStateOf(emptyList<FirmwareEntry>()) }
    var selected by remember { mutableStateOf<FirmwareEntry?>(null) }
    var slot by remember { mutableStateOf<AppPartition?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var exportFile by remember { mutableStateOf<File?>(null) }
    var importing by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf<String?>(null) }
    var layoutVersion by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var sourceFilter by remember { mutableStateOf("All") }
    var chipFilter by remember(state.chipInfo?.chip) {
        mutableStateOf(state.chipInfo?.chip?.takeIf { it in setOf("ESP32-C3", "ESP32-S3") } ?: "All chips")
    }
    var favoritesOnly by remember { mutableStateOf(false) }
    val preferences = remember { context.getSharedPreferences("catalog-favorites", 0) }
    var favorites by remember { mutableStateOf(preferences.getStringSet("ids", emptySet())?.toSet() ?: emptySet()) }
    fun toggleFavorite(id: String) {
        favorites = if (id in favorites) favorites - id else favorites + id
        preferences.edit().putStringSet("ids", favorites.toSet()).apply()
    }
    fun matches(vararg fields: String) = query.isBlank() || fields.any { it.contains(query.trim(), ignoreCase = true) }
    val layoutPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val image = selected
        if (uri != null && image != null) {
            try {
                library.importLayout(uri, image)
                layoutVersion++
                message = "Layout manifest imported"
            } catch (e: Exception) { message = e.message ?: "Invalid manifest" }
        }
    }
    LaunchedEffect(Unit) { entries = withContext(Dispatchers.IO) { library.list() } }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            scope.launch {
                try {
                    val entry = withContext(Dispatchers.IO) {
                        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Imported app"
                        library.import(uri, name)
                    }
                    entries = withContext(Dispatchers.IO) { library.list() }
                    selected = entry
                    message = "Imported ${entry.name}"
                } catch (e: Exception) { message = e.message ?: "Import failed" }
                finally { importing = false }
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = exportFile
        if (uri != null && file != null) scope.launch {
            message = try {
                withContext(Dispatchers.IO) {
                    val expected = File(file.path + ".sha256").readText().trim()
                    val data = file.readBytes()
                    require(FirmwareLibrary.sha256(data) == expected) { "Backup checksum mismatch" }
                    context.contentResolver.openOutputStream(uri)?.use { it.write(data) } ?: error("Cannot export")
                }
                "Backup exported"
            } catch (e: Exception) { e.message ?: "Export failed" }
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Firmware library", style = MaterialTheme.typography.headlineSmall)
        Text("App images only. Library writes preserve the bootloader and partition table.")
        OutlinedButton(onClick = { importPicker.launch(arrayOf("*/*")) }, enabled = !state.busy && !importing) {
            Text("Import app .bin")
        }
        entries.forEach { entry ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp)) {
                    RadioButton(selected = selected?.id == entry.id, onClick = { selected = entry }, enabled = !state.busy)
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(entry.name, style = MaterialTheme.typography.titleMedium)
                        Text("${entry.chip} · ${entry.size / 1024} KB")
                        Text("SHA-256 ${entry.id.take(16)}…", style = MaterialTheme.typography.bodySmall)
                        firmwareCatalog.find { it.sha256 == entry.id }?.let { CatalogDetails(it) }
                    }
                }
            }
        }
        val info = state.chipInfo
        Text(if (info == null) "Connect a board in USB first." else "Connected: ${info.chip} · ${info.mac}")
        OutlinedButton(onClick = { slot = null; vm.inspectAppSlots() },
            enabled = info != null && !state.busy) { Text("Inspect app partitions") }
        state.appSlots.forEach { target ->
            Row {
                RadioButton(selected = slot == target, onClick = { slot = target }, enabled = !state.busy)
                Text("${target.label} · 0x%X · %d KB".format(target.offset, target.size / 1024),
                    Modifier.padding(start = 8.dp, top = 12.dp))
            }
        }
        val image = selected
        val target = slot
        val layout = remember(image, layoutVersion) { image?.let { runCatching { library.layout(it) }.getOrNull() } }
        if (image != null) {
            if (layout != null) {
                Text("Required layout · ${layout.flashBytes / 1024 / 1024} MB · " +
                    layout.offsets.sorted().joinToString { "0x%X".format(it) })
            } else {
                Text("A firmware-author layout manifest is required before writing.")
            }
            if (layout == null) OutlinedButton(
                onClick = { layoutPicker.launch(arrayOf("application/json", "*/*")) }, enabled = !state.busy
            ) { Text("Import layout manifest") }
        }
        Button(onClick = { confirm = true }, enabled = !state.busy && image != null && target != null &&
            info?.chip == image.chip && state.appSlots.contains(target) && image.size <= target.size &&
            (layout != null && target.offset in layout.offsets && info.flashSize == layout.flashBytes),
            modifier = Modifier.fillMaxWidth()) { Text("Back up, write & verify") }
        if (state.busy) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
        if (state.status.isNotEmpty()) Text(state.status)
        if (message.isNotEmpty()) Text(message)
        val backups by produceState(emptyList<File>(), state.status, state.busy, message) {
            if (!state.busy) value = withContext(Dispatchers.IO) { library.backupFiles() }
        }
        var deleting by remember { mutableStateOf<File?>(null) }
        deleting?.let { file ->
            AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete local backup?") },
                text = { Text(file.name + " may be your only recovery copy.") },
                confirmButton = { TextButton(enabled = !state.busy, onClick = {
                    message = if (file.delete()) {
                        File(file.path + ".sha256").delete()
                        "Deleted "+file.name
                    } else "Could not delete backup"
                    deleting = null
                }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } })
        }
        if (backups.isNotEmpty()) {
            Text("Full-flash backups", style = MaterialTheme.typography.titleMedium)
            Text("Exports may contain Wi-Fi passwords and private data. Choose secure storage.")
            backups.forEach { file ->
                TextButton(enabled = !state.busy, onClick = { deleting = file }) { Text("Delete "+file.name) }
                OutlinedButton(onClick = { exportFile = file; export.launch(file.name) }, enabled = !state.busy) {
                    Text("Export ${file.name}")
                }
            }
        }
        Text("Firmware catalog", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Search name, creator or board") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("All", "Downloadable", "Community").forEach { filter ->
                FilterChip(selected = sourceFilter == filter, onClick = { sourceFilter = filter }, label = { Text(filter) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("All chips", "ESP32-C3", "ESP32-S3").forEach { chip ->
                FilterChip(selected = chipFilter == chip, onClick = { chipFilter = chip }, label = { Text(chip) })
            }
        }
        Row {
            Checkbox(checked = favoritesOnly, onCheckedChange = { favoritesOnly = it })
            Text("Favorites only", Modifier.padding(top = 12.dp))
        }
        if (sourceFilter != "Community") {
        Text("Verified downloads", style = MaterialTheme.typography.titleMedium)
        Text("Pinned application images. Downloading adds an image to Library without flashing.")
        firmwareCatalog.filter { (chipFilter == "All chips" || it.chip == chipFilter) &&
            matches(it.name, it.creator, it.category, it.chip) &&
            (!favoritesOnly || it.sha256 in favorites) }.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CatalogDetails(item)
                    TextButton(onClick = { toggleFavorite(item.sha256) }) {
                        Text(if (item.sha256 in favorites) "★ Favorited" else "☆ Favorite")
                    }
                    OutlinedButton(enabled = downloading == null && !state.busy && !importing, onClick = {
                        downloading = item.name
                        scope.launch {
                            try {
                                val entry = withContext(Dispatchers.IO) { downloadCatalogImage(item, library) }
                                entries = withContext(Dispatchers.IO) { library.list() }
                                selected = entry
                                message = "Downloaded and verified ${entry.name}"
                            } catch (e: Exception) {
                                message = e.message ?: "Download failed"
                            } finally { downloading = null }
                        }
                    }) { Text(if (downloading == item.name) "Downloading…" else "Download to Library") }
                }
            }
        }
        }
        if (sourceFilter != "Downloadable") {
            CommunityPanel(query, chipFilter, favorites, favoritesOnly, ::toggleFavorite) { item, data ->
                val entry = withContext(Dispatchers.IO) { library.addCommunity(item, data) }
                entries = withContext(Dispatchers.IO) { library.list() }
                selected = entry
                message = "Downloaded and verified ${entry.name}"
            }
        }
    }
    if (confirm && selected != null && slot != null) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Write selected app partition?") },
        text = { Text("Board ${state.chipInfo?.mac}. A full backup will be saved and checked first. Writing overwrites ${slot!!.label}. Boot selection will remain unchanged.") },
        confirmButton = { TextButton(onClick = {
            val image = selected
            val target = slot
            confirm = false
            if (image != null && target != null) vm.flashLibrary(image, target)
        }) { Text("Write") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}

@Composable
private fun CatalogDetails(item: CatalogImage) {
    val uriHandler = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(item.icon, Modifier.padding(8.dp), style = MaterialTheme.typography.headlineMedium)
            }
            Column {
                Text(item.name, style = MaterialTheme.typography.titleMedium)
                Text("${item.chip} · ${item.category}", style = MaterialTheme.typography.labelMedium)
            }
        }
        Text(item.note, style = MaterialTheme.typography.bodyMedium)
        if (item.chip == "ESP32-C3") {
            Text("No official S3 build found in the reviewed sources.", style = MaterialTheme.typography.bodySmall)
        }
        Text("Creator: ${item.creator}", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { runCatching { uriHandler.openUri(item.repository) } }) { Text("GitHub") }
            TextButton(onClick = { runCatching { uriHandler.openUri(item.documentation) } }) { Text("Documentation") }
        }
    }
}
