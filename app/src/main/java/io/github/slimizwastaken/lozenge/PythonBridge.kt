package io.github.slimizwastaken.lozenge

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

sealed interface SoulseekEvent {
    data class Connection(val state: String) : SoulseekEvent
    data class SearchStarted(val token: Int) : SoulseekEvent
    data class SearchResult(val user: String, val token: Int, val files: List<SearchFile>, val slot: Boolean, val uploadSpeed: Long, val queued: Int) : SoulseekEvent
    data class SearchFile(val path: String, val size: Long, val bitrate: Int? = null, val duration: Int? = null, val vbr: Boolean = false, val sampleRate: Int? = null, val bitDepth: Int? = null, val relevance: Int = 0)
    data class Folder(val path: String, val files: List<SearchFile>)
    data class Speed(val download: Long, val upload: Long) : SoulseekEvent
    data class Browse(val user: String, val folders: List<Folder>) : SoulseekEvent
    data class BrowseFailed(val user: String) : SoulseekEvent
    data class Transfer(val direction: String, val user: String, val path: String, val status: String, val size: Long, val transferred: Long, val speed: Double, val eta: Long, val position: Int, val localPath: String, val detail: String = "") : SoulseekEvent
    data class TransferRemoved(val direction: String, val user: String, val path: String) : SoulseekEvent
    data class ShareFailed(val message: String) : SoulseekEvent
    data object ShareReady : SoulseekEvent
    data class Error(val message: String) : SoulseekEvent
}

class PythonBridge(context: Context) {
    companion object {
        private val thread = HandlerThread("soulseek-events").apply { start() }
        private val handler = Handler(thread.looper)
        private var coreUnavailable = false
    }
    private val mutableEvents = MutableSharedFlow<SoulseekEvent>(replay = 64, extraBufferCapacity = 512)
    val events = mutableEvents.asSharedFlow()
    private val mutableState = MutableStateFlow<SoulseekEvent.Connection>(SoulseekEvent.Connection("Starting"))
    val state = mutableState.asStateFlow()
    private var module: PyObject? = null
    private var running = true
    private val pendingEvents = ArrayDeque<SoulseekEvent>()

    init {
        handler.post {
            try {
                check(!coreUnavailable) { "Python core could not shut down; restart the app process" }
                if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
                module = Python.getInstance().getModule("bridge")
                module!!.callAttr("initialize", context.filesDir.resolve("config").path,
                    context.filesDir.resolve("data").path, context.getExternalFilesDir(null)!!.resolve("downloads").path)
                pump()
            } catch (error: Exception) {
                coreUnavailable = true
                android.util.Log.e("Lozenge", "Initialization failed", error)
                mutableState.value = SoulseekEvent.Connection("Initialization failed: ${error.message}")
                mutableEvents.tryEmit(SoulseekEvent.Error("Initialization failed: ${error.message}"))
            }
        }
    }

    private fun pump() {
        if (!running) return
        try {
            while (pendingEvents.isNotEmpty() && mutableEvents.tryEmit(pendingEvents.first())) {
                val event = pendingEvents.removeFirst()
                if (event is SoulseekEvent.Connection) mutableState.value = event
            }
            if (pendingEvents.isEmpty() && mutableEvents.subscriptionCount.value > 0) {
                module!!.callAttr("poll").asList().forEach { item ->
                try {
                val json = JSONObject(item.toString())
                val event = when (json.getString("kind")) {
                    "connection" -> SoulseekEvent.Connection(json.getString("state"))
                    "search_started" -> SoulseekEvent.SearchStarted(json.getInt("token"))
                    "search_result" -> {
                        val files = json.getJSONArray("files")
                        SoulseekEvent.SearchResult(json.getString("user"), json.getInt("token"),
                            (0 until files.length()).map { index -> files.getJSONObject(index).let {
                                SoulseekEvent.SearchFile(it.getString("path"), it.getLong("size"),
                                    if (it.isNull("bitrate")) null else it.getInt("bitrate"),
                                    if (it.isNull("duration")) null else it.getInt("duration"),
                                    it.optInt("vbr") == 1,
                                    if (it.isNull("sample_rate")) null else it.getInt("sample_rate"),
                                    if (it.isNull("bit_depth")) null else it.getInt("bit_depth"),
                                    it.optInt("relevance", 0))
                            } }, json.getBoolean("slot"), json.getLong("upload_speed"), json.getInt("queued"))
                    }
                    "speed" -> SoulseekEvent.Speed(json.getLong("download"), json.getLong("upload"))
                    "browse" -> {
                        val folders = json.getJSONArray("folders")
                        SoulseekEvent.Browse(json.getString("user"), (0 until folders.length()).map { index ->
                            val folder = folders.getJSONObject(index)
                            val files = folder.getJSONArray("files")
                            SoulseekEvent.Folder(folder.getString("path"), (0 until files.length()).map { fileIndex ->
                                files.getJSONObject(fileIndex).let { SoulseekEvent.SearchFile(it.getString("path"), it.getLong("size")) }
                            })
                        })
                    }
                    "browse_failed" -> SoulseekEvent.BrowseFailed(json.getString("user"))
                    "transfer" -> SoulseekEvent.Transfer(json.getString("direction"), json.getString("user"), json.getString("path"),
                        json.getString("status"), json.getLong("size"), json.getLong("transferred"), json.getDouble("speed"), json.getLong("eta"), json.getInt("position"), json.getString("local_path"), json.optString("detail"))
                    "transfer_removed" -> SoulseekEvent.TransferRemoved(json.getString("direction"), json.getString("user"), json.getString("path"))
                    "share_failed" -> SoulseekEvent.ShareFailed(json.getString("message"))
                    "share_ready" -> SoulseekEvent.ShareReady
                    "error" -> SoulseekEvent.Error(json.getString("message"))
                    else -> SoulseekEvent.Error("Unknown event")
                }
                pendingEvents.addLast(event)
                } catch (error: Exception) {
                    pendingEvents.addLast(SoulseekEvent.Error("Event processing failed: ${error.message}"))
                }
                }
            }
        } catch (error: Exception) {
            if (pendingEvents.isEmpty()) pendingEvents.addLast(SoulseekEvent.Error("Event processing failed: ${error.message}"))
        }
        handler.postDelayed({ pump() }, if (pendingEvents.isEmpty()) 100 else 10)
    }

    private fun call(name: String, vararg args: String) {
        handler.post {
            try { checkNotNull(module) { "Service not initialized" }.callAttr(name, *args) }
            catch (error: Exception) {
                val detail = if (name == "connect") "Check your account and try again." else error.message
                mutableEvents.tryEmit(if (name == "set_share") SoulseekEvent.ShareFailed("$name failed: $detail") else SoulseekEvent.Error("$name failed: $detail"))
            }
        }
    }

    fun connect(username: String, password: String) = call("connect", username, password)
    fun disconnect() = call("disconnect")
    fun search(query: String) = call("search", query)
    fun download(user: String, path: String, size: Long) = call("download", user, path, size.toString())
    fun downloadFolder(user: String, path: String, root: String = path) = call("download_folder", user, path, root)
    fun transferAction(direction: String, user: String, path: String, action: String) = call("transfer_action", direction, user, path, action)
    fun transferGroupAction(direction: String, user: String, folder: String, action: String) = call("transfer_group_action", direction, user, folder, action)
    fun clearQueue(direction: String, completedOnly: Boolean) = call("clear_queue", direction, completedOnly.toString())
    fun setLimits(download: Int, upload: Int) = call("set_limits", download.toString(), upload.toString())
    fun setShare(path: String) = call("set_share", path)
    fun browse(user: String) = call("browse", user)
    fun cancelBrowse(user: String) = call("cancel_browse", user)

    fun close() {
        handler.post {
            running = false
            try { module?.callAttr("shutdown") }
            catch (error: Exception) {
                coreUnavailable = true
                android.util.Log.e("Lozenge", "Python shutdown failed", error)
            }
        }
    }
}
