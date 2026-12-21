package io.github.slimizwastaken.lozenge

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BrowseScreen(service: SoulseekService?, target: Pair<String, String>? = null, consumed: () -> Unit = {}) {
    var username by rememberSaveable { mutableStateOf("") }
    var path by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(target) {
        if (target != null) { username = target.first; path = target.second; consumed() }
    }
    val browse by (service?.browseState ?: remember { MutableStateFlow(BrowseState()) }).collectAsState()
    val context = LocalContext.current
    BackHandler(enabled = path.isNotEmpty()) { path = path.substringBeforeLast('\\', "") }
    val prefix = if (path.isEmpty()) "" else "$path\\"
    val directories = remember(browse.folders, path) {
        browse.folders.mapNotNull { folder ->
            if (!folder.path.startsWith(prefix) || folder.path == path) null
            else folder.path.removePrefix(prefix).substringBefore('\\').takeIf { it.isNotEmpty() }
        }.distinct().sortedBy { it.lowercase() }
    }
    val files = browse.folders.firstOrNull { it.path == path }?.files.orEmpty()
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(16.dp))
        ScreenTitle("Browse")
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(username, { username = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Soulseek username") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { if (username.isNotBlank()) { if (username.trim() != browse.user) { path = ""; consumed() }; service?.browse(username.trim()) } }),
            trailingIcon = { TextButton(onClick = { if (username.trim() != browse.user) { path = ""; consumed() }; service?.browse(username.trim()) }, enabled = username.isNotBlank() && service != null) { Text("Open") } })
        when {
            browse.error != null -> {
                StateMessage("Unable to browse", browse.error!!)
                OutlinedButton(onClick = { service?.browse(browse.user) }, enabled = service != null) { Text("Retry") }
            }
            browse.loading -> Column(Modifier.padding(vertical = 24.dp)) {
                LoadingIndicator(Modifier.size(32.dp)); Spacer(Modifier.height(12.dp)); Text("Loading ${browse.user}'s shares…")
            }
            !browse.loaded -> StateMessage("Browse a user's files", "Enter a Soulseek username to see their shared folders.")
            browse.folders.isEmpty() -> StateMessage("No shared files", "${browse.user} has no accessible shared folders.")
            else -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (path.isNotEmpty()) TextButton(onClick = { path = path.substringBeforeLast('\\', "") }) { Text("‹ Back") }
                    Text(path.ifEmpty { browse.user }, modifier = Modifier.weight(1f).padding(vertical = 14.dp), style = MaterialTheme.typography.labelMedium)
                    if (path.isNotEmpty()) TextButton(onClick = {
                        (browse.folders.map { it.path }.filter { it == path || it.startsWith("$path\\") } + path)
                            .distinct().forEach { folder -> service?.bridge?.downloadFolder(browse.user, folder, path) }
                    }) { Text("Folder ↓") }
                }
                HorizontalDivider()
                LazyColumn {
                    items(directories) { directory ->
                        Text(directory, Modifier.fillMaxWidth().clickable { path = prefix + directory }.padding(vertical = 14.dp), style = MaterialTheme.typography.titleSmall)
                        HorizontalDivider()
                    }
                    items(files) { file ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(file.path, style = MaterialTheme.typography.bodyMedium)
                                Text(Formatter.formatFileSize(context, file.size), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                            }
                            TextButton(onClick = { service?.bridge?.download(browse.user, prefix + file.path, file.size) }) { Text("↓") }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
