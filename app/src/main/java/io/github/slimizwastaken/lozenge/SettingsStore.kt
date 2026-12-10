package io.github.slimizwastaken.lozenge

import android.content.Context
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.tink.AeadSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.LegacyKeysetSerialization
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.integration.android.SharedPrefKeysetReader
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

data class AppSettings(
    val username: String = "", val password: String = "", val downloadUri: String = "", val shareUri: String = "",
    val downloadLimit: Int = 0, val uploadLimit: Int = 0, val exported: Set<String> = emptySet(), val autoConnect: Boolean = false,
) {
    override fun toString(): String = "AppSettings(username=<redacted>, password=<redacted>)"
}

private object SettingsSerializer : Serializer<AppSettings> {
    override val defaultValue = AppSettings()
    override suspend fun readFrom(input: InputStream): AppSettings {
        val text = input.readBytes().decodeToString()
        if (text.isEmpty()) return defaultValue
        val json = JSONObject(text)
        val exported = json.optJSONArray("exported")
        return AppSettings(json.optString("username"), json.optString("password"), json.optString("downloadUri"),
            json.optString("shareUri"), json.optInt("downloadLimit"), json.optInt("uploadLimit"),
            if (exported == null) emptySet() else (0 until exported.length()).map { exported.getString(it) }.toSet(), json.optBoolean("autoConnect"))
    }
    override suspend fun writeTo(value: AppSettings, output: OutputStream) {
        output.write(JSONObject().put("username", value.username).put("password", value.password)
            .put("downloadUri", value.downloadUri).put("shareUri", value.shareUri)
            .put("downloadLimit", value.downloadLimit).put("uploadLimit", value.uploadLimit)
            .put("exported", org.json.JSONArray(value.exported.toList())).put("autoConnect", value.autoConnect).toString().encodeToByteArray())
    }
}

class SettingsStore(context: Context) {
    companion object {
        @Volatile private var instance: SettingsStore? = null
        fun get(context: Context): SettingsStore = instance ?: synchronized(this) {
            instance ?: SettingsStore(context.applicationContext).also { instance = it }
        }
    }
    private val store = run {
        AeadConfig.register()
        val masterKeyUri = "android-keystore://soulseek_settings_key"
        val masterAead = AndroidKeystoreKmsClient.getOrGenerateNewAeadKey(masterKeyUri)
        AndroidKeysetManager.Builder()
            .withSharedPref(context, "soulseek_keyset", "soulseek_keys")
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(masterKeyUri)
            .build()
        val keyset = LegacyKeysetSerialization.parseEncryptedKeyset(
            SharedPrefKeysetReader(context, "soulseek_keyset", "soulseek_keys"), masterAead, byteArrayOf()
        )
        val aead = keyset.getPrimitive(Aead::class.java)
        DataStoreFactory.create(serializer = AeadSerializer(aead, SettingsSerializer, "soulseek-settings-v1".encodeToByteArray()),
            produceFile = { context.filesDir.resolve("settings.enc") })
    }
    val data: Flow<AppSettings> = store.data
    suspend fun update(transform: (AppSettings) -> AppSettings) { store.updateData(transform) }
}
