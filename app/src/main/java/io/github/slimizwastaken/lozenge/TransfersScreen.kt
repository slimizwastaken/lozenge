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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TransfersScreen(service: SoulseekService?) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selectedTransfer by rememberSaveable { mutableStateOf<String?>(null) }
    val transfers by (service?.transfers ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val direction = if (tab == 0) "download" else "upload"
    val visible = transfers.filter { it.direction == direction }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(16.dp))
        ScreenTitle("Transfers")
        PrimaryTabRow(selectedTabIndex = tab) {
            listOf("Downloads", "Uploads").forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
            }
        }
        if (service == null) {
            StateMessage("Starting transfers", "Connecting to the Soulseek service…")
        } else if (visible.isEmpty()) {
            StateMessage(if (tab == 0) "No downloads" else "No uploads",
                if (tab == 0) "Downloads you start from Search or Browse appear here." else "Uploads requested by other users appear here.")
        } else LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
            items(visible, key = { "${it.direction}:${it.user}:${it.path}" }) { transfer ->
                val key = "${transfer.direction}:${transfer.user}:${transfer.path}"
                val active = transfer.status == "Transferring"
                val paused = transfer.status == "Paused"
                val ended = transfer.status == "Finished" || transfer.status == "Cancelled"
                val dismiss = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
                    if (value != SwipeToDismissBoxValue.Settled && !ended) {
                        service.bridge.transferAction(direction, transfer.user, transfer.path, if (paused) "retry" else "pause")
                    }
                    false
                })
                SwipeToDismissBox(state = dismiss, modifier = Modifier.animateItem(placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec()), backgroundContent = {
                    Box(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                        Text(if (paused) "Resume" else "Pause", color = MaterialTheme.colorScheme.primary)
                    }
                }) {
                    Surface(onClick = { selectedTransfer = if (selectedTransfer == key) null else key },
                        shape = selectionShape(selectedTransfer == key),
                        color = if (selectedTransfer == key) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text(transfer.path.substringAfterLast('\\'), style = MaterialTheme.typography.titleSmall)
                            Text("${transfer.user} · ${transfer.status}", style = MaterialTheme.typography.bodySmall)
                            if (transfer.detail.isNotEmpty()) Text(transfer.detail, style = MaterialTheme.typography.bodySmall)
                            val progress = if (transfer.size > 0) (transfer.transferred.toFloat() / transfer.size).coerceIn(0f, 1f) else 0f
                            Spacer(Modifier.height(8.dp))
                            if (active) LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(6.dp))
                            val context = LocalContext.current
                            val size = "${Formatter.formatFileSize(context, transfer.transferred)} / ${Formatter.formatFileSize(context, transfer.size)}"
                            val speed = if (active) " · ${Formatter.formatFileSize(context, transfer.speed.toLong())}/s · ${transfer.eta}s left" else ""
                            val queue = if (transfer.position > 0) " · #${transfer.position}" else ""
                            Text(size + speed + queue, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold))
                            Row {
                                if (!ended) TextButton(onClick = { service.bridge.transferAction(direction, transfer.user, transfer.path, if (paused) "retry" else "pause") }) { Text(if (paused) "Resume" else "Pause") }
                                if (!ended) TextButton(onClick = { service.bridge.transferAction(direction, transfer.user, transfer.path, "cancel") }) { Text("Cancel") }
                                if (!active && !paused && transfer.status != "Finished") TextButton(onClick = { service.bridge.transferAction(direction, transfer.user, transfer.path, "retry") }) { Text("Retry") }
                            }
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    if (visible.any { it.status != "Finished" && it.status != "Cancelled" }) ExpressiveActions(listOf(
        MenuAction("Pause all", R.drawable.ic_pause, visible.any { it.status != "Paused" && it.status != "Finished" && it.status != "Cancelled" }) {
            visible.filter { it.status != "Paused" && it.status != "Finished" && it.status != "Cancelled" }.forEach {
                service?.bridge?.transferAction(direction, it.user, it.path, "pause")
            }
        },
        MenuAction("Resume all", R.drawable.ic_play, visible.any { it.status == "Paused" }) {
            visible.filter { it.status == "Paused" }.forEach { service?.bridge?.transferAction(direction, it.user, it.path, "retry") }
        }
    ), Modifier.align(Alignment.BottomEnd).padding(bottom = 16.dp))
    }
}
