package com.glassesminds.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val ollamaUrl: String = "", val visionModel: String = "moondream:1.8b-v2-fp16",
    val groqKey: String = "", val chatModel: String = "openai/gpt-oss-120b",
    val weatherUrl: String = "", val rotation: Int = 270,
    val autoSpeak: Boolean = true, val voiceName: String = "",
    val mirrorPhoto: Boolean = false, val amapKey: String = "",
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val alias = "glassesminds-settings-v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun secret(name: String): String {
        val encoded = prefs.getString(name, null)?.takeIf { it.isNotBlank() } ?: return ""
        val parts = encoded.split(":")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }
    private fun encrypt(value: String): String? {
        if (value.isBlank()) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(value.trim().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    fun load(): AppSettings {
        val json = JSONObject(prefs.getString("config", "{}") ?: "{}")
        return AppSettings(json.optString("ollamaUrl"), json.optString("visionModel", "moondream:1.8b-v2-fp16"),
            secret("key"), json.optString("chatModel", AppSettings().chatModel), json.optString("weatherUrl"),
            json.optInt("rotation", 270), json.optBoolean("autoSpeak", true), json.optString("voiceName"),
            mirrorPhoto = json.optBoolean("mirrorPhoto", false), amapKey = secret("amapKey"))
    }
    fun save(settings: AppSettings) {
        val json = JSONObject().put("ollamaUrl", settings.ollamaUrl.trim()).put("visionModel", settings.visionModel.trim())
            .put("chatModel", settings.chatModel.trim()).put("weatherUrl", settings.weatherUrl.trim())
            .put("rotation", settings.rotation).put("mirrorPhoto", settings.mirrorPhoto)
            .put("autoSpeak", settings.autoSpeak).put("voiceName", settings.voiceName)
        check(prefs.edit().putString("config", json.toString()).putString("key", encrypt(settings.groqKey))
            .putString("amapKey", encrypt(settings.amapKey)).commit()) { "设置保存失败" }
    }
}
