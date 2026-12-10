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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SearchScreen(service: SoulseekService?, openLink: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("Any format") }
    var bitrate by rememberSaveable { mutableIntStateOf(0) }
    var freeSlot by rememberSaveable { mutableStateOf(false) }
    var formatMenu by remember { mutableStateOf(false) }
    var bitrateMenu by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val search by (service?.searchState ?: remember { kotlinx.coroutines.flow.MutableStateFlow(SearchState()) }).collectAsState()
    val connection by (service?.bridge?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(SoulseekEvent.Connection("Starting")) }).collectAsState()
    val results = remember(search.results, format, bitrate, freeSlot) {
        search.results.filter { !freeSlot || it.slot }.flatMap { result ->
            result.files.filter { file ->
                (format == "Any format" || file.path.substringAfterLast('.', "").equals(format, true)) &&
                    (bitrate == 0 || (file.bitrate ?: 0) >= bitrate)
            }.map { result.user to it }
        }.distinctBy { it.first to it.second.path }.groupBy({ it.first }, { it.second })
    }
    val context = LocalContext.current
    if (showLink) AlertDialog(onDismissRequest = { showLink = false }, title = { Text("Open Soulseek link") },
        text = { OutlinedTextField(link, { link = it }, singleLine = true, label = { Text("slsk://username/folder") }) },
        confirmButton = { TextButton(onClick = { showLink = false; openLink(link.trim()) }, enabled = link.isNotBlank()) { Text("Open") } },
        dismissButton = { TextButton(onClick = { showLink = false }) { Text("Cancel") } })
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(16.dp))
        ScreenTitle("Search")
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            singleLine = true, label = { Text("Search Soulseek") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { if (query.isNotBlank()) service?.search(query.trim()) }),
            trailingIcon = { TextButton(onClick = { service?.search(query.trim()) }, enabled = query.isNotBlank() && service != null) { Text("Go") } })
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box {
                FilterChip(selected = format != "Any format", onClick = { formatMenu = true }, shape = selectionShape(format != "Any format"), label = { Text(format) })
                DropdownMenu(expanded = formatMenu, onDismissRequest = { formatMenu = false }) {
                    listOf("Any format", "MP3", "FLAC", "M4A", "OGG", "OPUS", "WAV").forEach { value ->
                        DropdownMenuItem(text = { Text(value) }, onClick = { format = value; formatMenu = false })
                    }
                }
            }
            Box {
                FilterChip(selected = bitrate > 0, onClick = { bitrateMenu = true }, shape = selectionShape(bitrate > 0), label = { Text(if (bitrate == 0) "Any bitrate" else "$bitrate+ kbps") })
                DropdownMenu(expanded = bitrateMenu, onDismissRequest = { bitrateMenu = false }) {
                    listOf(0, 128, 192, 256, 320).forEach { value ->
                        DropdownMenuItem(text = { Text(if (value == 0) "Any bitrate" else "$value+ kbps") }, onClick = { bitrate = value; bitrateMenu = false })
                    }
                }
            }
            FilterChip(selected = freeSlot, onClick = { freeSlot = !freeSlot }, shape = selectionShape(freeSlot), label = { Text("Free slot") })
        }
        HorizontalDivider()
        when {
            search.error != null -> StateMessage("Search unavailable", search.error!!)
            search.searching && results.isEmpty() -> Column(Modifier.padding(vertical = 24.dp)) {
                LoadingIndicator(Modifier.size(32.dp)); Spacer(Modifier.height(12.dp)); Text("Waiting for results…")
            }
            results.isEmpty() -> StateMessage(
                if (search.token == null) "Find music and files" else "No matching results",
                if (connection.state != "Connected") "Connect in Settings to start searching." else if (search.token == null) "Search across the Soulseek network." else "Try a different search or loosen your filters."
            )
            else -> LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 88.dp)) {
                results.forEach { (user, files) ->
                    item(key = "user:$user") { Text(user, Modifier.animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec()).padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleMedium) }
                    files.groupBy { it.path.substringBeforeLast('\\', "") }.forEach { (folder, folderFiles) ->
                        item(key = "folder:$user:$folder") {
                            Row(Modifier.animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec()).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(folder.ifEmpty { "Shared files" }, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
                                TextButton(onClick = { service?.bridge?.downloadFolder(user, folder) }, enabled = folder.isNotEmpty()) { Text("Folder ↓") }
                            }
                        }
                        items(folderFiles, key = { "file:$user:${it.path}" }) { file ->
                            val duration = file.duration?.let { "%d:%02d".format(it / 60, it % 60) } ?: "—"
                            val details = "${Formatter.formatFileSize(context, file.size)} · ${file.bitrate?.let { "$it kbps" } ?: "— kbps"} · $duration"
                            Row(Modifier.animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec()).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text(file.path.substringAfterLast('\\'), style = MaterialTheme.typography.bodyMedium)
                                    Text(details, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                                }
                                TextButton(onClick = { service?.bridge?.download(user, file.path, file.size) }) { Text("↓") }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
    ExpressiveActions(listOf(
        MenuAction("New search", R.drawable.ic_search, listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            scope.launch { listState.animateScrollToItem(0); query = ""; focusRequester.requestFocus() }
        },
        MenuAction("Open Soulseek link", R.drawable.ic_link) { showLink = true }
    ), Modifier.align(Alignment.BottomEnd).padding(bottom = 16.dp))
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
