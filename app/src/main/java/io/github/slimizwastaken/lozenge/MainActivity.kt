@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package io.github.slimizwastaken.lozenge

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var service by mutableStateOf<SoulseekService?>(null)
    private var incomingLink by mutableStateOf<String?>(null)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as SoulseekService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 31) {
            splashScreen.setOnExitAnimationListener { splash ->
                splash.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
                    .withEndAction { splash.remove() }.start()
            }
        }
        if (intent?.action == Intent.ACTION_VIEW) incomingLink = intent.dataString
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            val context = LocalContext.current
            val dark = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else if (dark) darkColorScheme() else lightColorScheme()
            val shapes = Shapes(extraSmall = ShapeDefaults.Small, small = ShapeDefaults.Medium,
                medium = ShapeDefaults.Large, large = ShapeDefaults.LargeIncreased,
                extraLarge = ShapeDefaults.ExtraLargeIncreased)
            MaterialExpressiveTheme(colorScheme = colors, motionScheme = MotionScheme.expressive(), shapes = shapes) {
                SoulseekShell(service, incomingLink) { incomingLink = null }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, SoulseekService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        unbindService(connection)
        service = null
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) incomingLink = intent.dataString
    }
}

private enum class Destination(val label: String) { SEARCH("Search"), TRANSFERS("Transfers"), BROWSE("Browse"), SETTINGS("Settings") }

@Composable
private fun SoulseekShell(service: SoulseekService?, incomingLink: String?, consumed: () -> Unit) {
    var selected by rememberSaveable { mutableStateOf(Destination.SEARCH) }
    val screenState = rememberSaveableStateHolder()
    var browseTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var linkError by remember { mutableStateOf<String?>(null) }
    fun openFolder(folder: RemoteFolder) {
        browseTarget = folder.user to folder.path
        selected = Destination.BROWSE
        service?.browse(folder.user)
    }
    fun openLink(link: String) {
        val decoded = if (link.startsWith("slsk://", ignoreCase = true)) Uri.decode(link.substring(7)) else ""
        val user = decoded.substringBefore('/').trim()
        val path = decoded.substringAfter('/', "").trim('/').replace('/', '\\')
        if (user.isEmpty() || user.contains('\\')) { linkError = "Enter a valid slsk://username/path link."; return }
        openFolder(RemoteFolder(user, path))
    }
    LaunchedEffect(incomingLink, service) {
        if (incomingLink != null && service != null) { openLink(incomingLink); consumed() }
    }
    linkError?.let { message ->
        AlertDialog(onDismissRequest = { linkError = null }, title = { Text("Invalid Soulseek link") },
            text = { Text(message) }, confirmButton = { TextButton(onClick = { linkError = null }) { Text("OK") } })
    }
    Scaffold(bottomBar = {
        ShortNavigationBar {
            Destination.entries.forEach { destination ->
                val icon = when (destination) {
                    Destination.SEARCH -> R.drawable.ic_search
                    Destination.TRANSFERS -> R.drawable.ic_transfers
                    Destination.BROWSE -> R.drawable.ic_browse
                    Destination.SETTINGS -> R.drawable.ic_settings
                }
                val active = selected == destination
                val indicatorColor by animateColorAsState(if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                    MaterialTheme.motionScheme.fastEffectsSpec())
                ShortNavigationBarItem(selected = active, onClick = { selected = destination },
                    colors = ShortNavigationBarItemDefaults.colors(selectedIndicatorColor = Color.Transparent),
                    icon = { Box(Modifier.size(width = 64.dp, height = 32.dp).background(
                        indicatorColor,
                        selectionShape(active, ShapeDefaults.Medium)), contentAlignment = Alignment.Center) {
                        Icon(painterResource(icon), contentDescription = null)
                    } }, label = { Text(destination.label) })
            }
        }
    }) { padding ->
        Surface(modifier = Modifier.fillMaxSize().padding(padding)) {
            val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
            val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            AnimatedContent(selected, transitionSpec = {
                (fadeIn(effects) + slideInHorizontally(spatial) { it / 12 }) togetherWith
                    (fadeOut(effects) + slideOutHorizontally(spatial) { -it / 12 })
            }, label = "screen") { destination ->
                screenState.SaveableStateProvider(destination.name) {
                    when (destination) {
                        Destination.SEARCH -> SearchScreen(service, ::openLink, ::openFolder)
                        Destination.TRANSFERS -> TransfersScreen(service)
                        Destination.BROWSE -> BrowseScreen(service, browseTarget) { browseTarget = null }
                        Destination.SETTINGS -> SettingsScreen(service)
                    }
                }
            }
        }
    }
}

@Composable
fun ScreenTitle(title: String) {
    Text(title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold))
}
