package com.markcraft.core.batch.desktop

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.model.DesktopCredentials
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Secure persistence contract for Desktop pairing credentials (SPEC_DELTA_V2.md §2.1).
 */
interface DesktopCredentialsStore {
    fun load(): DesktopCredentials?
    fun save(credentials: DesktopCredentials)
    fun clear()
}

/**
 * [EncryptedSharedPreferences]-backed credential store storing:
 * `server_id`, `server_name`, `last_known_ips`, `port`, `access_token`, and `paired_at`.
 *
 * Security policy (M-2):
 * - NEVER degrades silently to plaintext `SharedPreferences`.
 * - If KeyStore / AEAD decryption fails (corrupted key or backup restore mismatch),
 *   deletes the corrupted encrypted store and recreates a clean encrypted store (treating state as UNPAIRED).
 */
@Singleton
class EncryptedDesktopCredentialsStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : DesktopCredentialsStore {

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Synchronized
    private fun getOrCreatePrefs(): SharedPreferences? {
        cachedPrefs?.let { return it }
        return createEncryptedPreferencesOrReset().also { cachedPrefs = it }
    }

    override fun load(): DesktopCredentials? = try {
        val prefs = getOrCreatePrefs() ?: return null
        val serverId = prefs.getString(KEY_SERVER_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val accessToken = prefs.getString(KEY_ACCESS_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val serverName = prefs.getString(KEY_SERVER_NAME, serverId).orEmpty().ifBlank { serverId }
        val port = prefs.getInt(KEY_PORT, DesktopConstants.DEFAULT_PORT)
        val pairedAt = prefs.getLong(KEY_PAIRED_AT, 0L)
        val ipsJson = prefs.getString(KEY_LAST_KNOWN_IPS, "[]").orEmpty()
        val ips = runCatching {
            val arr = JSONArray(ipsJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val ip = arr.optString(i).trim()
                    if (ip.isNotEmpty()) add(ip)
                }
            }
        }.getOrDefault(emptyList())

        DesktopCredentials(
            serverId = serverId,
            serverName = serverName,
            lastKnownIps = ips,
            port = port,
            accessToken = accessToken,
            pairedAt = pairedAt,
        )
    } catch (_: GeneralSecurityException) {
        resetCorruptedStore()
        null
    } catch (_: IOException) {
        resetCorruptedStore()
        null
    } catch (_: RuntimeException) {
        resetCorruptedStore()
        null
    }

    override fun save(credentials: DesktopCredentials) {
        try {
            val prefs = getOrCreatePrefs() ?: return
            val ipsArray = JSONArray().apply {
                credentials.lastKnownIps
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .forEach { put(it) }
            }
            prefs.edit()
                .putString(KEY_SERVER_ID, credentials.serverId)
                .putString(KEY_SERVER_NAME, credentials.serverName)
                .putString(KEY_LAST_KNOWN_IPS, ipsArray.toString())
                .putInt(KEY_PORT, credentials.port)
                .putString(KEY_ACCESS_TOKEN, credentials.accessToken)
                .putLong(KEY_PAIRED_AT, credentials.pairedAt)
                .apply()
        } catch (_: GeneralSecurityException) {
            resetCorruptedStore()
        } catch (_: IOException) {
            resetCorruptedStore()
        } catch (_: RuntimeException) {
            resetCorruptedStore()
        }
    }

    override fun clear() {
        try {
            cachedPrefs?.edit()?.clear()?.apply()
        } catch (_: Throwable) {
            // Fall through to hard delete
        } finally {
            resetCorruptedStore()
        }
    }

    @Synchronized
    private fun resetCorruptedStore() {
        cachedPrefs = null
        runCatching { context.deleteSharedPreferences(SECURE_PREFS_NAME) }
    }

    private fun createEncryptedPreferencesOrReset(): SharedPreferences? =
        try {
            buildEncryptedPrefs()
        } catch (_: Throwable) {
            // Wipe corrupted encrypted file & attempt one clean rebuild; NEVER fall back to plaintext
            runCatching { context.deleteSharedPreferences(SECURE_PREFS_NAME) }
            runCatching { buildEncryptedPrefs() }.getOrNull()
        }

    private fun buildEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    companion object {
        private const val SECURE_PREFS_NAME = "markcraft_desktop_credentials_encrypted"

        private const val KEY_SERVER_ID = "server_id"
        private const val KEY_SERVER_NAME = "server_name"
        private const val KEY_LAST_KNOWN_IPS = "last_known_ips"
        private const val KEY_PORT = "port"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_PAIRED_AT = "paired_at"
    }
}
