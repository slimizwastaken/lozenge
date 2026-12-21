package io.github.slimizwastaken.lozenge

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
fun SettingsScreen(service: SoulseekService?) {
    val settings by (service?.settings ?: remember { MutableStateFlow<AppSettings?>(null) }).collectAsState()
    val message by (service?.settingsMessage ?: remember { MutableStateFlow<String?>(null) }).collectAsState()
    val connection by (service?.bridge?.state ?: remember { MutableStateFlow(SoulseekEvent.Connection("Starting")) }).collectAsState()
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var downloadLimit by remember { mutableStateOf("0") }
    var uploadLimit by remember { mutableStateOf("0") }
    var folderError by remember { mutableStateOf<String?>(null) }
    var pendingDownloadUri by remember { mutableStateOf<Uri?>(null) }
    var pendingShareUri by remember { mutableStateOf<Uri?>(null) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        if (!loaded && settings != null) {
            username = settings!!.username
            downloadLimit = settings!!.downloadLimit.toString()
            uploadLimit = settings!!.uploadLimit.toString()
            loaded = true
        }
    }
    val context = LocalContext.current
    fun persist(uri: Uri, flags: Int): Boolean = try {
        context.contentResolver.takePersistableUriPermission(uri, flags)
        folderError = null
        true
    } catch (error: SecurityException) {
        folderError = "Could not retain access to that folder."
        false
    }
    val downloadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && persist(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) pendingDownloadUri = uri
    }
    val sharePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && persist(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)) pendingShareUri = uri
    }
    LaunchedEffect(service, connection.state, pendingDownloadUri, pendingShareUri) {
        if (service != null) {
            pendingDownloadUri?.let { service.setDownloadFolder(it); pendingDownloadUri = null }
            if (connection.state != "Starting" && !connection.state.startsWith("Initialization failed")) {
                pendingShareUri?.let { service.setShareFolder(it); pendingShareUri = null }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Spacer(Modifier.height(8.dp))
        ScreenTitle("Settings")
        Text("Connection · ${connection.state}", style = MaterialTheme.typography.bodyMedium)
        if (settings == null) StateMessage("Loading settings", message ?: "Opening encrypted account storage…")
        else {
            HorizontalDivider()
            Text("Account", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(username, { username = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text(if (settings!!.password.isNotEmpty()) "Password (saved)" else "Password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val secret = password.ifEmpty { if (username == settings!!.username) settings!!.password else "" }
                    service?.connect(username.trim(), secret)
                    password = ""
                }, enabled = connection.state !in setOf("Connected", "Connecting", "Reconnecting") && username.isNotBlank() && (password.isNotEmpty() || (username == settings!!.username && settings!!.password.isNotEmpty()))) { Text("Connect") }
                OutlinedButton(onClick = { service?.disconnect() }) { Text("Disconnect") }
            }
            HorizontalDivider()
            Text("Folders", style = MaterialTheme.typography.titleMedium)
            Text(if (settings!!.downloadUri.isEmpty()) "Downloads: app storage" else "Downloads: selected folder", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { downloadPicker.launch(null) }) { Text("Choose download folder") }
            Text(if (settings!!.shareUri.isEmpty()) "Sharing: no folder selected" else "Sharing: selected folder", style = MaterialTheme.typography.bodyMedium)
            Text("Shared files are copied into app storage when selected. Select the folder again to refresh.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { sharePicker.launch(null) }, enabled = connection.state != "Starting") { Text("Choose share folder") }
            OutlinedButton(onClick = { service?.stopSharing() }, enabled = connection.state != "Starting") { Text("Stop sharing") }
        }
            HorizontalDivider()
            Text("Speed limits", style = MaterialTheme.typography.titleMedium)
            Text("KiB/s; 0 means unlimited", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(downloadLimit, { downloadLimit = it.filter(Char::isDigit) }, label = { Text("Download") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            OutlinedTextField(uploadLimit, { uploadLimit = it.filter(Char::isDigit) }, label = { Text("Upload") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            Button(onClick = { service?.updateLimits(downloadLimit.toIntOrNull() ?: 0, uploadLimit.toIntOrNull() ?: 0) },
                enabled = downloadLimit.toIntOrNull() != null && uploadLimit.toIntOrNull() != null) { Text("Save limits") }
        }
        (folderError ?: message)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        HorizontalDivider()
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
        Text("A Soulseek client powered by Nicotine+", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(16.dp))
    }
}
