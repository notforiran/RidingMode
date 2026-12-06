package com.ridemode.app.intercom.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.ridemode.app.intercom.core.PairedRider
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

data class StoredPairedRider(
    val peerIdHex: String,
    val peerName: String,
    val pairKey: ByteArray,
    val pairedAtMs: Long,
) {
    fun toPublic(): PairedRider = PairedRider(
        peerIdHex = peerIdHex,
        peerName = peerName,
        pairedAtMs = pairedAtMs,
    )

    override fun equals(other: Any?): Boolean =
        other is StoredPairedRider &&
            peerIdHex == other.peerIdHex &&
            peerName == other.peerName &&
            pairKey.contentEquals(other.pairKey) &&
            pairedAtMs == other.pairedAtMs

    override fun hashCode(): Int {
        var result = peerIdHex.hashCode()
        result = 31 * result + peerName.hashCode()
        result = 31 * result + pairKey.contentHashCode()
        result = 31 * result + pairedAtMs.hashCode()
        return result
    }
}

interface IntercomPairRepository {
    fun deviceIdHex(): String
    fun deviceIdBytes(): ByteArray
    fun displayName(): String
    fun setDisplayName(name: String)
    fun listRiders(): List<PairedRider>
    fun allStoredRiders(): List<StoredPairedRider>
    fun getRider(peerIdHex: String): StoredPairedRider?
    fun saveRider(peerIdHex: String, peerName: String, pairKey: ByteArray, pairedAtMs: Long)
    fun updatePeerName(peerIdHex: String, peerName: String)
    fun forgetRider(peerIdHex: String)
}

/**
 * Encrypted persistent store for local Intercom identity ([deviceIdHex], [displayName]) and paired
 * riders' permanent keys. Uses an AndroidKeyStore AES-256-GCM key over an app-private file and
 * never depends on deprecated Jetpack security libraries or stores plaintext passwords.
 */
class PairStore(context: Context) : IntercomPairRepository {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val storeFile = File(appContext.filesDir, FILE_NAME)
    private val tempFile = File(appContext.filesDir, "$FILE_NAME.tmp")

    private var cached: StorePayload = loadOrCreateLocked()

    override fun deviceIdHex(): String = synchronized(lock) { cached.deviceIdHex }

    override fun deviceIdBytes(): ByteArray = synchronized(lock) { PairingCrypto.hexToBytes(cached.deviceIdHex) }

    override fun displayName(): String = synchronized(lock) { cached.displayName }

    override fun setDisplayName(name: String) {
        val clean = name.trim().ifEmpty { PairingCrypto.defaultDisplayName(cached.deviceIdHex) }.take(16)
        synchronized(lock) {
            cached = cached.copy(displayName = clean)
            persistLocked(cached)
        }
    }

    override fun listRiders(): List<PairedRider> = synchronized(lock) {
        cached.riders.map { it.toPublic() }
    }

    override fun allStoredRiders(): List<StoredPairedRider> = synchronized(lock) {
        cached.riders.map { it.copy(pairKey = it.pairKey.copyOf()) }
    }

    override fun getRider(peerIdHex: String): StoredPairedRider? = synchronized(lock) {
        val found = cached.riders.firstOrNull { it.peerIdHex.equals(peerIdHex, ignoreCase = true) }
        found?.copy(pairKey = found.pairKey.copyOf())
    }

    override fun saveRider(peerIdHex: String, peerName: String, pairKey: ByteArray, pairedAtMs: Long) {
        val normalizedId = peerIdHex.lowercase()
        val entry = StoredPairedRider(
            peerIdHex = normalizedId,
            peerName = peerName.trim().ifEmpty { "Rider" }.take(16),
            pairKey = pairKey.copyOf(),
            pairedAtMs = pairedAtMs,
        )
        synchronized(lock) {
            val remaining = cached.riders.filterNot { it.peerIdHex.equals(normalizedId, ignoreCase = true) }
            cached = cached.copy(riders = listOf(entry) + remaining)
            persistLocked(cached)
        }
    }

    override fun updatePeerName(peerIdHex: String, peerName: String) {
        val clean = peerName.trim().take(16)
        if (clean.isEmpty()) return
        synchronized(lock) {
            var changed = false
            val updated = cached.riders.map { r ->
                if (r.peerIdHex.equals(peerIdHex, ignoreCase = true) && r.peerName != clean) {
                    changed = true
                    r.copy(peerName = clean)
                } else {
                    r
                }
            }
            if (changed) {
                cached = cached.copy(riders = updated)
                persistLocked(cached)
            }
        }
    }

    override fun forgetRider(peerIdHex: String) {
        synchronized(lock) {
            val updated = cached.riders.filterNot { it.peerIdHex.equals(peerIdHex, ignoreCase = true) }
            if (updated.size != cached.riders.size) {
                cached = cached.copy(riders = updated)
                persistLocked(cached)
            }
        }
    }

    private fun loadOrCreateLocked(): StorePayload {
        if (storeFile.exists()) {
            try {
                val raw = storeFile.readBytes()
                if (raw.size > IV_BYTES) {
                    val iv = raw.copyOfRange(0, IV_BYTES)
                    val cipherBytes = raw.copyOfRange(IV_BYTES, raw.size)
                    val cipher = Cipher.getInstance(CIPHER_TRANSFORM)
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                    val plain = cipher.doFinal(cipherBytes)
                    return parseJson(String(plain, Charsets.UTF_8))
                }
            } catch (_: Exception) {
                // Corrupt or key-invalidated store resets cleanly to a fresh deviceId.
            }
        }
        val freshId = PairingCrypto.generateDeviceIdHex()
        val fresh = StorePayload(
            deviceIdHex = freshId,
            displayName = PairingCrypto.defaultDisplayName(freshId),
            riders = emptyList(),
        )
        persistLocked(fresh)
        return fresh
    }

    private fun persistLocked(payload: StorePayload) {
        val plain = toJson(payload).toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plain)
            val blob = ByteArray(iv.size + cipherBytes.size)
            iv.copyInto(blob, 0)
            cipherBytes.copyInto(blob, iv.size)
            tempFile.writeBytes(blob)
            if (!tempFile.renameTo(storeFile)) {
                storeFile.writeBytes(blob)
                tempFile.delete()
            }
        } finally {
            PairingCrypto.wipe(plain)
        }
    }

    private fun parseJson(text: String): StorePayload {
        val root = JSONObject(text)
        val idHex = root.optString("deviceIdHex").takeIf { it.length == PairingCrypto.DEVICE_ID_BYTES * 2 }
            ?: PairingCrypto.generateDeviceIdHex()
        val name = root.optString("displayName").ifBlank { PairingCrypto.defaultDisplayName(idHex) }.take(16)
        val arr = root.optJSONArray("riders") ?: JSONArray()
        val riders = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val peerId = obj.optString("peerIdHex").lowercase()
                val peerName = obj.optString("peerName")
                val keyB64 = obj.optString("pairKeyB64")
                val pairedAt = obj.optLong("pairedAtMs", 0L)
                if (peerId.length == PairingCrypto.DEVICE_ID_BYTES * 2 && keyB64.isNotBlank()) {
                    val key = Base64.decode(keyB64, Base64.NO_WRAP)
                    if (key.size == PairingCrypto.KEY_BYTES) {
                        add(StoredPairedRider(peerId, peerName.ifBlank { "Rider" }.take(16), key, pairedAt))
                    }
                }
            }
        }
        return StorePayload(idHex, name, riders)
    }

    private fun toJson(payload: StorePayload): String {
        val root = JSONObject()
        root.put("deviceIdHex", payload.deviceIdHex)
        root.put("displayName", payload.displayName)
        val arr = JSONArray()
        for (r in payload.riders) {
            arr.put(
                JSONObject().apply {
                    put("peerIdHex", r.peerIdHex)
                    put("peerName", r.peerName)
                    put("pairKeyB64", Base64.encodeToString(r.pairKey, Base64.NO_WRAP))
                    put("pairedAtMs", r.pairedAtMs)
                },
            )
        }
        root.put("riders", arr)
        return root.toString()
    }

    private fun getOrCreateAesKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private data class StorePayload(
        val deviceIdHex: String,
        val displayName: String,
        val riders: List<StoredPairedRider>,
    )

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ridemode_intercom_store_key"
        private const val CIPHER_TRANSFORM = "AES/GCM/NoPadding"
        private const val FILE_NAME = "intercom_pairs.enc"
        private const val IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
