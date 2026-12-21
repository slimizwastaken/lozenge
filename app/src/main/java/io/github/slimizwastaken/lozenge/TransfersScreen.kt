package io.github.slimizwastaken.lozenge

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

private data class TransferFolder(val folder: RemoteFolder, val files: List<SoulseekEvent.Transfer>) {
    val finished get() = files.count { it.status == "Finished" }
    val active get() = files.count { it.status == "Transferring" }
    val size get() = files.sumOf { it.size.coerceAtLeast(0) }
    val transferred get() = files.sumOf { it.transferred.coerceIn(0, it.size.coerceAtLeast(0)) }
    val speed get() = files.filter { it.status == "Transferring" }.sumOf { it.speed }.toLong()
    val progress get() = if (size > 0) (transferred.toDouble() / size).toFloat() else if (finished == files.size) 1f else 0f
    val status get() = when {
        finished == files.size -> "Finished"
        active > 0 -> "Transferring"
        files.all { it.status in setOf("Finished", "Cancelled") } -> "Cancelled"
        files.any { it.status == "Paused" } && files.all { it.status in setOf("Paused", "Finished", "Cancelled") } -> "Paused"
        files.any { it.status.startsWith("Queued") || it.status == "Getting status" } -> "Queued"
        files.map { it.status }.distinct().size == 1 -> files.first().status
        else -> "Mixed"
    }
}

private fun SoulseekEvent.Transfer.canPause() = status !in setOf("Finished", "Paused", "Cancelled")
private fun SoulseekEvent.Transfer.canResume() = status == "Paused"
private fun SoulseekEvent.Transfer.canCancel() = status !in setOf("Finished", "Cancelled")
private fun SoulseekEvent.Transfer.canRetry() = status !in setOf("Finished", "Paused", "Transferring", "Getting status") && !status.startsWith("Queued")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TransfersScreen(service: SoulseekService?) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<RemoteFolder?>(null) }
    var confirmation by remember { mutableStateOf<String?>(null) }
    val transfers by (service?.transfers ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val direction = if (tab == 0) "download" else "upload"
    val visible = remember(transfers, direction) { transfers.filter { it.direction == direction } }
    val folders = remember(visible) {
        visible.groupBy { RemoteFolder(it.user, it.path.substringBeforeLast('\\', "")) }
            .map { (folder, files) -> TransferFolder(folder, files.sortedBy { it.path }) }
            .sortedWith(compareByDescending<TransferFolder> { it.active > 0 }.thenBy { it.folder.name.lowercase() })
    }
    val context = LocalContext.current
    val selectedFolder = folders.firstOrNull { it.folder == selected }
    if (selectedFolder != null) TransferFolderSheet(selectedFolder, direction, service, onClose = { selected = null })
    if (confirmation != null) AlertDialog(
        onDismissRequest = { confirmation = null },
        title = { Text(if (confirmation == "completed") "Clear completed?" else "Clear all ${if (tab == 0) "downloads" else "uploads"}?") },
        text = { Text(if (confirmation == "completed") "Remove finished transfers from this list. Files stay on disk." else "Cancel ongoing transfers and remove every transfer from this list. Completed files stay on disk.") },
        confirmButton = {
            TextButton(onClick = { service?.bridge?.clearQueue(direction, confirmation == "completed"); confirmation = null }) { Text("Clear") }
        },
        dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } }
    )
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(16.dp))
        ScreenTitle("Transfers")
        PrimaryTabRow(selectedTabIndex = tab) {
            listOf("Downloads", "Uploads").forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index; selected = null }, text = { Text(title) })
            }
        }
        if (visible.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${countLabel(folders.size, "folder")} · ${countLabel(visible.size, "file")}", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = { confirmation = "completed" }, enabled = visible.any { it.status == "Finished" }) { Text("Clear completed") }
                TextButton(onClick = { confirmation = "all" }) { Text("Clear all") }
            }
        }
        when {
            service == null -> StateMessage("Starting transfers", "Connecting to the Soulseek service…")
            folders.isEmpty() -> StateMessage(if (tab == 0) "No downloads" else "No uploads",
                if (tab == 0) "Downloads you start from Search or Browse appear here." else "Uploads requested by other users appear here.")
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(folders, key = { folderKey(it.folder) }) { group ->
                    Card(onClick = { selected = group.folder }, shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth().animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec())) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(group.folder.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(group.folder.subtitle, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                StatusPill(group.status)
                            }
                            FolderProgress(group.progress, group.active > 0)
                            Text("${group.finished}/${countLabel(group.files.size, "file")} · ${Formatter.formatFileSize(context, group.transferred)} / ${Formatter.formatFileSize(context, group.size)}" +
                                if (group.active > 0) " · ${Formatter.formatFileSize(context, group.speed)}/s" else "",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FolderProgress(progress: Float, active: Boolean) {
    Box(Modifier.fillMaxWidth().height(16.dp), contentAlignment = Alignment.Center) {
        if (active) LinearWavyProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TransferFolderSheet(group: TransferFolder, direction: String, service: SoulseekService?, onClose: () -> Unit) {
    val context = LocalContext.current
    var remove by remember { mutableStateOf(false) }
    fun action(name: String) {
        service?.bridge?.transferGroupAction(direction, group.folder.user, group.folder.path, name)
    }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text("Remove folder transfers?") },
        text = { Text("Cancel any ongoing transfers and remove these entries. Completed files stay on disk.") },
        confirmButton = { TextButton(onClick = { action("remove"); remove = false; onClose() }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { remove = false }) { Text("Keep") } })
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(0.9f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(group.folder.name, style = MaterialTheme.typography.titleLarge)
                    Text(group.folder.user, style = MaterialTheme.typography.bodyMedium)
                    val parent = group.folder.path.substringBeforeLast('\\', "")
                    if (parent.isNotEmpty()) Text(parent, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    StatusPill(group.status)
                    FolderProgress(group.progress, group.active > 0)
                    Text("${group.finished}/${countLabel(group.files.size, "file")} · ${Formatter.formatFileSize(context, group.transferred)} / ${Formatter.formatFileSize(context, group.size)}",
                        style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { action("pause") }, enabled = group.files.any { it.canPause() }, modifier = Modifier.weight(1f)) { Text("Pause") }
                        OutlinedButton(onClick = { action("resume") }, enabled = group.files.any { it.canResume() }, modifier = Modifier.weight(1f)) { Text("Resume") }
                        OutlinedButton(onClick = { action("retry") }, enabled = group.files.any { it.canRetry() }, modifier = Modifier.weight(1f)) { Text("Retry") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { action("cancel") }, enabled = group.files.any { it.canCancel() }) { Text("Cancel") }
                        TextButton(onClick = { remove = true }) { Text("Remove") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = onClose) { Text("Close") }
                    }
                    HorizontalDivider()
                }
            }
            items(group.files, key = { it.path }) { transfer ->
                val progress = if (transfer.size > 0) (transfer.transferred.toDouble() / transfer.size).toFloat() else if (transfer.status == "Finished") 1f else 0f
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(transfer.path.substringAfterLast('\\'), style = MaterialTheme.typography.titleSmall)
                    Text(transfer.status, style = MaterialTheme.typography.bodySmall)
                    if (transfer.detail.isNotEmpty()) Text(transfer.detail, style = MaterialTheme.typography.bodySmall)
                    FolderProgress(progress, transfer.status == "Transferring")
                    Text("${Formatter.formatFileSize(context, transfer.transferred)} / ${Formatter.formatFileSize(context, transfer.size)}" +
                        (if (transfer.status == "Transferring") " · ${Formatter.formatFileSize(context, transfer.speed.toLong())}/s · ${transfer.eta}s left" else "") +
                        (if (transfer.position > 0) " · #${transfer.position}" else ""), style = MaterialTheme.typography.bodySmall)
                    Row {
                        fun fileAction(action: String) { service?.bridge?.transferAction(direction, transfer.user, transfer.path, action) }
                        if (transfer.canResume()) TextButton(onClick = { fileAction("retry") }) { Text("Resume") }
                        if (transfer.canPause()) TextButton(onClick = { fileAction("pause") }) { Text("Pause") }
                        if (transfer.canCancel()) TextButton(onClick = { fileAction("cancel") }) { Text("Cancel") }
                        if (transfer.canRetry()) TextButton(onClick = { fileAction("retry") }) { Text("Retry") }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}
