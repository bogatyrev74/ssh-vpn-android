package dev.sshvpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Server number [index] (from 1) in a config is unusable. */
class BadServerException(val index: Int, val problem: Problem) : Exception("server $index: $problem")

/** Connection settings, encrypted with a key held in the Android Keystore. */
class Store(private val ctx: Context) : HostKeyStore {
    private val prefs = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)

    fun save(servers: List<SshConfig>) {
        val cipher = Cipher.getInstance(AES).apply { init(Cipher.ENCRYPT_MODE, secret()) }
        val blob = cipher.iv + cipher.doFinal(toJson(servers).toByteArray())
        prefs.edit().putString("cfg", Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    fun load(): List<SshConfig> {
        val saved = prefs.getString("cfg", null)
            ?: return if (BuildConfig.SEED_CONFIG.isEmpty()) emptyList() else parse(BuildConfig.SEED_CONFIG)
        return runCatching {
            val blob = Base64.decode(saved, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(AES)
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, blob, 0, 12))
            parse(String(cipher.doFinal(blob, 12, blob.size - 12)))
        }.getOrElse {
            VpnState.log(ctx.getString(R.string.log_config_unreadable))
            emptyList()
        }
    }

    override fun get(host: String, port: Int): String? = prefs.getString("hk:$host:$port", null)

    override fun put(host: String, port: Int, value: String) {
        prefs.edit().putString("hk:$host:$port", value).apply()
        VpnState.log(ctx.getString(R.string.log_host_key, value))
    }

    fun forgetHostKey(host: String, port: Int) = prefs.edit().remove("hk:$host:$port").apply()

    private fun secret(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("cfg", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder("cfg", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    companion object {
        private const val AES = "AES/GCM/NoPadding"

        /** Parses {"servers":[{host, port?, user, password?, key?}]}; throws if it is invalid. */
        fun parse(text: String): List<SshConfig> {
            val arr = JSONObject(text).getJSONArray("servers")
            return (0 until arr.length()).map { i ->
                val j = arr.getJSONObject(i)
                val c = SshConfig(
                    j.getString("host").trim(), j.optInt("port", 22), j.getString("user").trim(),
                    j.optString("password"), j.optString("key").trim(),
                )
                c.problem()?.let { throw BadServerException(i + 1, it) }
                c
            }
        }

        fun toJson(servers: List<SshConfig>): String {
            val arr = JSONArray()
            servers.forEach {
                arr.put(
                    JSONObject().put("host", it.host).put("port", it.port).put("user", it.user)
                        .put("password", it.password).put("key", it.privateKey)
                )
            }
            return JSONObject().put("servers", arr).toString(2).replace("\\/", "/")
        }
    }
}
