package io.github.slimizwastaken.lozenge

import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import java.util.Locale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

data class RemoteFolder(val user: String, val path: String) {
    val name: String get() = path.substringAfterLast('\\').ifEmpty { "Shared files" }
    val subtitle: String
        get() = listOf(user, path.substringBeforeLast('\\', "").substringAfterLast('\\'))
            .filter { it.isNotEmpty() }.joinToString(" · ")
}

private data class SearchFolder(
    val folder: RemoteFolder,
    val files: List<SoulseekEvent.SearchFile>,
    val uploadSpeed: Long,
    val hasSlot: Boolean,
    val relevance: Int
)

private fun SoulseekEvent.SearchFile.formatName() =
    path.substringAfterLast('\\').substringAfterLast('.', "").uppercase(Locale.ROOT).ifEmpty { "FILE" }

private fun SoulseekEvent.SearchFile.qualityLabel(): String {
    val format = formatName()
    val details = when (format) {
        "FLAC" -> listOfNotNull(bitDepth?.takeIf { it > 0 }?.let { "$it-bit" },
            sampleRate?.takeIf { it > 0 }?.let { "${it / 1000.0} kHz" }).joinToString(" / ")
        "MP3" -> listOfNotNull(bitrate?.takeIf { it > 0 }?.let { "$it kbps" },
            "VBR".takeIf { vbr }).joinToString(" ")
        else -> bitrate?.takeIf { it > 0 }?.let { "$it kbps" }.orEmpty()
    }
    return listOf(format, details).filter { it.isNotEmpty() }.joinToString(" ")
}

private fun SearchFolder.formatBadge(): String {
    val formats = files.groupBy { it.formatName() }
    val dominant = formats.maxByOrNull { it.value.size }?.value.orEmpty()
    val quality = dominant.groupingBy { it.qualityLabel() }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
    return if (formats.size > 1) "$quality · Mixed" else quality
}

@Composable
fun StatusPill(text: String, modifier: Modifier = Modifier) {
    Surface(modifier = modifier, shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SearchScreen(service: SoulseekService?, openLink: (String) -> Unit, openFolder: (RemoteFolder) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("Any format") }
    var bitrate by rememberSaveable { mutableIntStateOf(0) }
    var freeSlot by rememberSaveable { mutableStateOf(false) }
    var sortMode by rememberSaveable { mutableStateOf("Most relevant") }
    var sortMenu by remember { mutableStateOf(false) }
    var formatMenu by remember { mutableStateOf(false) }
    var bitrateMenu by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<RemoteFolder?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun resetList() { listState.requestScrollToItem(0) }
    val focusRequester = remember { FocusRequester() }
    val search by (service?.searchState ?: remember { kotlinx.coroutines.flow.MutableStateFlow(SearchState()) }).collectAsState()
    val connection by (service?.bridge?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(SoulseekEvent.Connection("Starting")) }).collectAsState()
    val results = remember(search.results, format, bitrate, freeSlot, sortMode) {
        val groups = search.results.filter { !freeSlot || it.slot }.flatMap { result ->
            result.files.map { file ->
                RemoteFolder(result.user, file.path.substringBeforeLast('\\', "")) to (result to file)
            }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (folder, entries) ->
            val files = entries.map { it.second }.distinctBy { it.path }
            if (files.none { file ->
                    (format == "Any format" || file.formatName().equals(format, true)) &&
                        (bitrate == 0 || (file.bitrate ?: 0) >= bitrate)
                }) null
            else SearchFolder(folder, files, entries.maxOf { it.first.uploadSpeed }, entries.any { it.first.slot },
                files.maxOfOrNull { it.relevance } ?: 0)
        }
        when (sortMode) {
            "Speed" -> groups.sortedWith(compareByDescending<SearchFolder> { it.uploadSpeed }.thenBy { it.folder.name.lowercase() })
            "Name A–Z" -> groups.sortedBy { it.folder.name.lowercase() }
            "File count" -> groups.sortedWith(compareByDescending<SearchFolder> { it.files.size }.thenBy { it.folder.name.lowercase() })
            else -> groups.sortedWith(compareByDescending<SearchFolder> { it.relevance }
                .thenByDescending { it.files.size }.thenByDescending { it.uploadSpeed }
                .thenByDescending { it.hasSlot }.thenBy { it.folder.name.lowercase() })
        }
    }
    val context = LocalContext.current
    var followTop by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) followTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    LaunchedEffect(results) {
        if (followTop && !listState.isScrollInProgress && results.isNotEmpty()) resetList()
    }
    val atTop by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 } }
    if (showLink) AlertDialog(onDismissRequest = { showLink = false }, title = { Text("Open Soulseek link") },
        text = { OutlinedTextField(link, { link = it }, singleLine = true, label = { Text("slsk://username/folder") }) },
        confirmButton = { TextButton(onClick = { showLink = false; openLink(link.trim()) }, enabled = link.isNotBlank()) { Text("Open") } },
        dismissButton = { TextButton(onClick = { showLink = false }) { Text("Cancel") } })
    results.firstOrNull { it.folder == selected }?.let { result ->
        SearchFolderSheet(result, service, onBrowse = { selected = null; openFolder(result.folder) }, onClose = { selected = null },
            onFolderDownload = {
                service?.bridge?.downloadFolder(result.folder.user, result.folder.path)
                selected = null
                scope.launch { snackbar.showSnackbar("Folder download requested") }
            })
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(16.dp))
            ScreenTitle("Search")
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                shape = MaterialTheme.shapes.extraLarge, singleLine = true, label = { Text("Search Soulseek") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (query.isNotBlank()) { selected = null; followTop = true; resetList(); service?.search(query.trim()) } }),
                trailingIcon = { TextButton(onClick = { selected = null; followTop = true; resetList(); service?.search(query.trim()) }, enabled = query.isNotBlank() && service != null) { Text("Go") } })
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    FilterChip(selected = format != "Any format", onClick = { formatMenu = true }, shape = MaterialTheme.shapes.extraLarge, label = { Text(format) })
                    DropdownMenu(expanded = formatMenu, onDismissRequest = { formatMenu = false }) {
                        listOf("Any format", "MP3", "FLAC", "M4A", "OGG", "OPUS", "WAV").forEach { value ->
                            DropdownMenuItem(text = { Text(value) }, onClick = { format = value; formatMenu = false; followTop = true; resetList() })
                        }
                    }
                }
                Box {
                    FilterChip(selected = bitrate > 0, onClick = { bitrateMenu = true }, shape = MaterialTheme.shapes.extraLarge, label = { Text(if (bitrate == 0) "Any bitrate" else "$bitrate+ kbps") })
                    DropdownMenu(expanded = bitrateMenu, onDismissRequest = { bitrateMenu = false }) {
                        listOf(0, 128, 192, 256, 320).forEach { value ->
                            DropdownMenuItem(text = { Text(if (value == 0) "Any bitrate" else "$value+ kbps") }, onClick = { bitrate = value; bitrateMenu = false; followTop = true; resetList() })
                        }
                    }
                }
                FilterChip(selected = freeSlot, onClick = { freeSlot = !freeSlot; followTop = true; resetList() }, shape = MaterialTheme.shapes.extraLarge, label = { Text("Free slot") })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(countLabel(results.size, "folder"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                Box {
                    FilterChip(selected = sortMode != "Most relevant", onClick = { sortMenu = true },
                        shape = MaterialTheme.shapes.extraLarge, label = { Text(sortMode) })
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        listOf("Most relevant", "Speed", "Name A–Z", "File count").forEach { mode ->
                            DropdownMenuItem(text = { Text(mode) }, onClick = {
                                sortMode = mode
                                sortMenu = false
                                followTop = true
                                resetList()
                            })
                        }
                    }
                }
            }
            if (search.error != null && results.isNotEmpty()) {
                Text(search.error!!, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            when {
                search.error != null && results.isEmpty() -> StateMessage("Search unavailable", search.error!!)
                search.searching && results.isEmpty() -> Column(Modifier.padding(vertical = 24.dp)) {
                    LoadingIndicator(Modifier.size(32.dp)); Spacer(Modifier.height(12.dp)); Text("Waiting for results…")
                }
                results.isEmpty() -> StateMessage(
                    if (search.token == null) "Find music and files" else "No matching results",
                    if (connection.state != "Connected") "Connect in Settings to start searching." else if (search.token == null) "Search across the Soulseek network." else "Try a different search or loosen your filters."
                )
                else -> LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(results, key = { folderKey(it.folder) }) { result ->
                        Card(onClick = { selected = result.folder }, modifier = Modifier.fillMaxWidth()
                            .animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec()),
                            shape = MaterialTheme.shapes.large) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(result.folder.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(result.folder.subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically) {
                                    StatusPill(result.formatBadge())
                                    Text("${countLabel(result.files.size, "file")} · ${Formatter.formatFileSize(context, result.uploadSpeed.coerceAtLeast(0))}/s${if (result.hasSlot) " · Free slot" else ""}",
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
        ExpressiveActions(listOf(
            MenuAction("New search", R.drawable.ic_search, !atTop) {
                scope.launch { listState.animateScrollToItem(0); query = ""; focusRequester.requestFocus() }
            },
            MenuAction("Open Soulseek link", R.drawable.ic_link) { showLink = true }
        ), Modifier.align(Alignment.BottomEnd).padding(bottom = 16.dp))
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp))
    }
}

fun countLabel(count: Int, noun: String) = "$count $noun${if (count == 1) "" else "s"}"

fun folderKey(folder: RemoteFolder) = "${folder.user.length}:${folder.user}${folder.path}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchFolderSheet(result: SearchFolder, service: SoulseekService?, onBrowse: () -> Unit, onClose: () -> Unit, onFolderDownload: () -> Unit) {
    val context = LocalContext.current
    val transfers by (service?.transfers ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val byPath = remember(transfers, result.folder.user) {
        transfers.filter { it.direction == "download" && it.user == result.folder.user }.associateBy { it.path }
    }
    var requested by remember { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(result.folder.name, style = MaterialTheme.typography.titleLarge)
                    Text(result.folder.user, style = MaterialTheme.typography.bodyMedium)
                    val parent = result.folder.path.substringBeforeLast('\\', "")
                    if (parent.isNotEmpty()) Text(parent, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    StatusPill(result.formatBadge())
                    val duration = result.files.sumOf { it.duration?.toLong() ?: 0 }
                    Text("${result.files.size} matched ${if (result.files.size == 1) "file" else "files"} · ${Formatter.formatFileSize(context, result.files.sumOf { it.size })}" +
                        if (duration > 0) " · ${duration / 60}m ${duration % 60}s" else "", style = MaterialTheme.typography.bodyMedium)
                    Text("Folder download requests all files in the remote folder.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onFolderDownload, enabled = service != null && result.folder.path.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Download folder") }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onBrowse, modifier = Modifier.weight(1f)) { Text("Browse files") }
                        TextButton(onClick = onClose) { Text("Close") }
                    }
                    HorizontalDivider()
                }
            }
            items(result.files, key = { it.path }) { file ->
                val transfer = byPath[file.path]
                val waiting = file.path in requested
                val status = transfer?.status
                val canRetry = status != null && status !in setOf("Finished", "Transferring", "Getting status") && !status.startsWith("Queued")
                val action = when {
                    waiting -> "Requested"
                    status == null -> "Download"
                    status == "Finished" -> "Downloaded"
                    status == "Paused" -> "Resume"
                    canRetry -> "Retry"
                    status == "Transferring" -> "Downloading"
                    else -> "Queued"
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file.path.substringAfterLast('\\'), style = MaterialTheme.typography.bodyMedium)
                        Text("${file.qualityLabel()} · ${Formatter.formatFileSize(context, file.size)}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = {
                        requested = requested + file.path
                        if (canRetry) service?.bridge?.transferAction("download", result.folder.user, file.path, "retry")
                        else service?.bridge?.download(result.folder.user, file.path, file.size)
                        scope.launch {
                            kotlinx.coroutines.delay(2000)
                            requested = requested - file.path
                        }
                    }, enabled = service != null && !waiting && (status == null || canRetry)) { Text(action) }
                }
                HorizontalDivider()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun selectionShape(selected: Boolean, unselected: CornerBasedShape = ShapeDefaults.Small): androidx.compose.ui.graphics.Shape {
    val density = LocalDensity.current
    val target = with(density) { (if (selected) ShapeDefaults.ExtraLarge else unselected).topStart.toPx(Size.Zero, this).toDp() }
    val radius by animateDpAsState(target, MaterialTheme.motionScheme.fastSpatialSpec())
    return RoundedCornerShape(radius.coerceAtLeast(0.dp))
}

@Composable
fun StateMessage(title: String, message: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
