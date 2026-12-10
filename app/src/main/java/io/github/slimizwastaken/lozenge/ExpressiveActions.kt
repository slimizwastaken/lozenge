package io.github.slimizwastaken.lozenge

import androidx.compose.material3.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource

data class MenuAction(val label: String, val icon: Int, val enabled: Boolean = true, val action: () -> Unit)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveActions(actions: List<MenuAction>, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val rotation by animateFloatAsState(if (expanded) 45f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    FloatingActionButtonMenu(expanded = expanded, modifier = modifier, button = {
        ToggleFloatingActionButton(checked = expanded, onCheckedChange = { expanded = it }) {
            Icon(painterResource(R.drawable.ic_add), contentDescription = if (expanded) "Close actions" else "Open actions", modifier = Modifier.rotate(rotation))
        }
    }) {
        actions.filter { it.enabled }.forEach { item ->
            FloatingActionButtonMenuItem(onClick = { expanded = false; item.action() },
                text = { Text(item.label) }, icon = { Icon(painterResource(item.icon), contentDescription = null) })
        }
    }
}
