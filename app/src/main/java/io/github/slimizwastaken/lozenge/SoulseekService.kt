package io.github.slimizwastaken.lozenge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SearchState(val token: Int? = null, val searching: Boolean = false, val results: List<SoulseekEvent.SearchResult> = emptyList(), val error: String? = null)
data class BrowseState(val user: String = "", val loading: Boolean = false, val folders: List<SoulseekEvent.Folder> = emptyList(), val error: String? = null, val loaded: Boolean = false)

class SoulseekService : Service() {
    inner class LocalBinder : Binder() { val service: SoulseekService get() = this@SoulseekService }
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var bridge: PythonBridge
        private set
    private var connection = "Starting"
    private var speed = "0 B/s down · 0 B/s up"
    private val mutableSearch = MutableStateFlow(SearchState())
    val searchState = mutableSearch.asStateFlow()
    private val mutableTransfers = MutableStateFlow<List<SoulseekEvent.Transfer>>(emptyList())
    val transfers = mutableTransfers.asStateFlow()
    private val mutableBrowse = MutableStateFlow(BrowseState())
    val browseState = mutableBrowse.asStateFlow()
    private val mutableSettings = MutableStateFlow<AppSettings?>(null)
    val settings = mutableSettings.asStateFlow()
    private val mutableSettingsMessage = MutableStateFlow<String?>(null)
    val settingsMessage = mutableSettingsMessage.asStateFlow()
    private var settingsStore: SettingsStore? = null
    private val exporting = mutableSetOf<String>()
    private val exportMutex = Mutex()
    private var pendingShare: String? = null
    private var searchTimeout: Job? = null
    private var browseTimeout: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockJob: Job? = null
    private var foregroundActive = false

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("soulseek", getString(R.string.connection_channel), NotificationManager.IMPORTANCE_LOW))
        manager.cancel(2)
        startForeground(1, notification())
        foregroundActive = true
        bridge = PythonBridge(applicationContext)
        scope.launch {
            try {
                val store = withContext(Dispatchers.IO) { SettingsStore.get(applicationContext) }
                settingsStore = store
                store.data.collect { value ->
                    val first = mutableSettings.value == null
                    mutableSettings.value = value
                    if (first) {
                        bridge.setLimits(value.downloadLimit, value.uploadLimit)
                        if (value.autoConnect && value.username.isNotBlank() && value.password.isNotEmpty()) bridge.connect(value.username, value.password)
                    }
                    mutableTransfers.value.forEach { exportFinished(it, value) }
                    stopIfIdle()
                }
            } catch (error: Exception) {
                mutableSettingsMessage.value = "Encrypted settings unavailable: ${error.message}"
            }
        }
        scope.launch { bridge.state.collect { connection = it.state; if (foregroundActive) manager.notify(1, notification()); stopIfIdle() } }
        scope.launch {
            bridge.events.collect { event ->
                if (event is SoulseekEvent.Speed) {
                    speed = "${event.download} B/s down · ${event.upload} B/s up"
                    if (foregroundActive) manager.notify(1, notification())
                }
                when (event) {
                    is SoulseekEvent.SearchStarted -> mutableSearch.value = SearchState(token = event.token, searching = true)
                    is SoulseekEvent.SearchResult -> if (event.token == mutableSearch.value.token) {
                        mutableSearch.value = mutableSearch.value.copy(searching = false, results = mutableSearch.value.results + event)
                    }
                    is SoulseekEvent.Error -> {
                        mutableSearch.value = mutableSearch.value.copy(searching = false, error = event.message)
                        mutableSettingsMessage.value = event.message
                    }
                    is SoulseekEvent.Transfer -> {
                        mutableTransfers.value = mutableTransfers.value.filterNot {
                            it.direction == event.direction && it.user == event.user && it.path == event.path
                        } + event
                        updateWakeLock()
                        mutableSettings.value?.let { exportFinished(event, it) }
                        stopIfIdle()
                    }
                    is SoulseekEvent.TransferRemoved -> {
                        mutableTransfers.value = mutableTransfers.value.filterNot {
                            it.direction == event.direction && it.user == event.user && it.path == event.path
                        }
                        updateWakeLock()
                        stopIfIdle()
                    }
                    SoulseekEvent.ShareReady -> {
                        val uri = pendingShare
                        if (uri != null) {
                            val previous = mutableSettings.value?.shareUri.orEmpty()
                            scope.launch {
                                try {
                                    checkNotNull(settingsStore).update { it.copy(shareUri = uri) }
                                    releaseSharePermission(previous, uri)
                                    mutableSettingsMessage.value = if (uri.isEmpty()) "Sharing stopped." else "Shared folder is ready."
                                } catch (error: Exception) {
                                    mutableSettingsMessage.value = "Could not save shared folder settings: ${error.message}"
                                } finally {
                                    pendingShare = null
                                }
                            }
                        }
                    }
                    is SoulseekEvent.ShareFailed -> {
                        val failedUri = pendingShare
                        pendingShare = null
                        failedUri?.let { releaseSharePermission(it, mutableSettings.value?.shareUri.orEmpty()) }
                        mutableSettingsMessage.value = "Could not update shared folder: ${event.message}"
                    }
                    is SoulseekEvent.Browse -> if (event.user == mutableBrowse.value.user && mutableBrowse.value.loading) {
                        browseTimeout?.cancel()
                        mutableBrowse.value = BrowseState(user = event.user, folders = event.folders, loaded = true)
                    }
                    is SoulseekEvent.BrowseFailed -> if (event.user == mutableBrowse.value.user && mutableBrowse.value.loading) {
                        browseTimeout?.cancel()
                        mutableBrowse.value = mutableBrowse.value.copy(loading = false, error = "Could not load this user's shares.")
                    }
                    is SoulseekEvent.Connection -> {
                        if (event.state != "Connected" && event.state != "Connecting") {
                            mutableSearch.value = mutableSearch.value.copy(searching = false)
                            if (mutableBrowse.value.loading) {
                                browseTimeout?.cancel()
                                mutableBrowse.value = mutableBrowse.value.copy(loading = false, error = "Connection interrupted. Please try again.")
                            }
                        }
                        if (event.state == "Login rejected") saveSettings { it.copy(autoConnect = false) }
                    }
                    else -> Unit
                }
            }
        }
    }

    fun search(query: String) {
        searchTimeout?.cancel()
        if (bridge.state.value.state != "Connected") {
            mutableSearch.value = SearchState(error = "Connect to Soulseek in Settings to search.")
        } else {
            mutableSearch.value = SearchState(searching = true)
            bridge.search(query)
            searchTimeout = scope.launch {
                kotlinx.coroutines.delay(15000)
                if (mutableSearch.value.searching) mutableSearch.value = mutableSearch.value.copy(searching = false)
            }
        }
    }

    fun browse(user: String) {
        browseTimeout?.cancel()
        if (bridge.state.value.state != "Connected") {
            mutableBrowse.value = BrowseState(user = user, error = "Connect to Soulseek in Settings to browse.")
        } else {
            mutableBrowse.value = BrowseState(user = user, loading = true)
            bridge.browse(user)
            browseTimeout = scope.launch {
                delay(30000)
                if (mutableBrowse.value.user == user && mutableBrowse.value.loading) {
                    mutableBrowse.value = mutableBrowse.value.copy(loading = false,
                        error = "The peer did not return its file list within 30 seconds. Try again.")
                    bridge.cancelBrowse(user)
                }
            }
        }
    }

    private fun saveSettings(update: (AppSettings) -> AppSettings) {
        scope.launch {
            try { checkNotNull(settingsStore).update(update) }
            catch (error: Exception) { mutableSettingsMessage.value = "Could not save settings: ${error.message}" }
        }
    }

    fun connect(username: String, password: String) {
        scope.launch {
            try {
                checkNotNull(settingsStore) { "Encrypted settings are not ready" }.update { it.copy(username = username, password = password, autoConnect = true) }
                startForegroundService(Intent(this@SoulseekService, SoulseekService::class.java))
                if (!foregroundActive) {
                    startForeground(1, notification())
                    foregroundActive = true
                }
                bridge.connect(username, password)
            } catch (error: Exception) { mutableSettingsMessage.value = "Could not save account securely: ${error.message}" }
        }
    }

    fun disconnect() {
        scope.launch {
            try {
                checkNotNull(settingsStore) { "Encrypted settings are not ready" }.update { it.copy(autoConnect = false) }
                bridge.disconnect()
            } catch (error: Exception) { mutableSettingsMessage.value = "Could not save connection preference: ${error.message}" }
        }
    }

    private fun updateWakeLock() {
        val active = mutableTransfers.value.any { it.status == "Transferring" }
        if (!active) {
            wakeLockJob?.cancel()
            wakeLockJob = null
            wakeLock?.let { if (it.isHeld) it.release() }
        } else if (wakeLockJob == null) {
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "soulseek:active-transfers")
                .apply { setReferenceCounted(false); wakeLock = this }
            wakeLockJob = scope.launch {
                while (true) {
                    if (!lock.isHeld) lock.acquire(60_000L)
                    delay(30_000L)
                }
            }
        }
    }

    private fun stopIfIdle() {
        val settings = mutableSettings.value ?: return
        if (settings.autoConnect || connection !in setOf("Disconnected", "Login rejected")) return
        if (mutableTransfers.value.any { it.status == "Transferring" }) return
        if (foregroundActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundActive = false
        }
        stopSelf()
    }

    fun updateLimits(download: Int, upload: Int) {
        saveSettings { it.copy(downloadLimit = download, uploadLimit = upload) }
        bridge.setLimits(download, upload)
        mutableSettingsMessage.value = "Speed limits updated."
    }

    fun setDownloadFolder(uri: Uri) {
        saveSettings { it.copy(downloadUri = uri.toString()) }
        mutableSettingsMessage.value = "Download folder selected."
    }

    fun setShareFolder(uri: Uri) {
        if (pendingShare != null) {
            if (uri.toString() != mutableSettings.value?.shareUri) releaseSharePermission(uri.toString(), pendingShare.orEmpty())
            return
        }
        pendingShare = uri.toString()
        mutableSettingsMessage.value = "Copying and scanning the shared folder…"
        scope.launch {
            try {
                val folder = withContext(Dispatchers.IO) { DocumentFolders.importShare(applicationContext, uri) }
                bridge.setShare(folder.path)
            } catch (error: Exception) {
                pendingShare = null
                releaseSharePermission(uri.toString(), mutableSettings.value?.shareUri.orEmpty())
                mutableSettingsMessage.value = "Could not import shared folder: ${error.message}"
            }
        }
    }

    private fun releaseSharePermission(oldUri: String, retainedUri: String) {
        if (oldUri.isEmpty() || oldUri == retainedUri || oldUri == mutableSettings.value?.downloadUri || oldUri == pendingShare) return
        runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(oldUri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun stopSharing() {
        if (pendingShare != null) return
        pendingShare = ""
        mutableSettingsMessage.value = "Stopping sharing…"
        bridge.setShare("")
    }

    private fun exportFinished(transfer: SoulseekEvent.Transfer, settings: AppSettings) {
        if (settings.downloadUri.isEmpty() || transfer.direction != "download" || transfer.status != "Finished" || transfer.localPath.isEmpty()) return
        val source = File(transfer.localPath)
        val identity = "${settings.downloadUri}\u0000${transfer.localPath}\u0000${source.lastModified()}\u0000${source.length()}"
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        if (key in settings.exported || !exporting.add(key)) return
        scope.launch {
            try {
                exportMutex.withLock {
                    withContext(Dispatchers.IO) {
                        DocumentFolders.exportDownload(applicationContext, Uri.parse(settings.downloadUri), source,
                            checkNotNull(getExternalFilesDir(null)).resolve("downloads"))
                    }
                }
                checkNotNull(settingsStore).update { it.copy(exported = it.exported + key) }
            } catch (error: Exception) {
                mutableSettingsMessage.value = "Could not copy download to selected folder: ${error.message}. The file remains in app storage."
            } finally { exporting.remove(key) }
        }
    }

    private fun notification(): Notification {
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "soulseek")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("${getString(R.string.app_name)} · $connection")
            .setContentText(speed)
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = binder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundActive) {
            startForeground(1, notification())
            foregroundActive = true
            stopIfIdle()
        }
        return START_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        bridge.disconnect()
        wakeLockJob?.cancel()
        wakeLockJob = null
        wakeLock?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundActive = false
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val reminder = Notification.Builder(this, "soulseek")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Transfers paused. Open Lozenge to resume.")
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(2, reminder)
        stopSelf(startId)
    }
    override fun onDestroy() {
        wakeLockJob?.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        bridge.close(); scope.cancel(); super.onDestroy()
    }
}
