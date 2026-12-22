package app.kalan

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-local encrypted cache for the last backend-signature-verified server pool.
 * This cache is not a substitute for BackendClient's ECDSA signature verification:
 * only PoolRepo may write it after setting verified=true from a signed source.
 */
internal object SecurePoolStore {
    private const val KEY_ALIAS = "saeedvpn_verified_pool_aes256_v1"
    private const val FILE_NAME = "verified_pool_v1.enc"
    private const val MAGIC = 0x53565031 // SVP1
    private const val MAX_BYTES = 1024 * 1024
    private const val MAX_AGE_MS = 15 * 60 * 1000L
    private val aad = "saeedvpn|verified-pool|v1".toByteArray(StandardCharsets.UTF_8)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun save(context: Context, entries: List<Pair<Server, Int>>) {
        if (entries.isEmpty()) {
            clear(context)
            return
        }
        require(entries.size <= MAX_POOL_SIZE) { "Verified pool cache accepts at most $MAX_POOL_SIZE entries" }
        val rows = JSONArray()
        entries.distinctBy { it.first.id }.forEach { (server, ping) ->
            rows.put(JSONObject().put("link", server.raw).put("ping", ping.coerceAtLeast(0)))
        }
        val plain = JSONObject()
            .put("version", 1)
            .put("verified", true)
            .put("savedAt", System.currentTimeMillis())
            .put("entries", rows)
            .toString().toByteArray(StandardCharsets.UTF_8)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size == 12) { "Unexpected AES-GCM IV length" }
        val encrypted = cipher.doFinal(plain)
        val blob = ByteBuffer.allocate(4 + 1 + iv.size + encrypted.size)
            .putInt(MAGIC)
            .put(iv.size.toByte())
            .put(iv)
            .put(encrypted)
            .array()
        require(blob.size <= MAX_BYTES) { "Encrypted pool cache is unexpectedly large" }

        val atomic = AtomicFile(File(context.filesDir, FILE_NAME))
        var stream: FileOutputStream? = null
        try {
            stream = atomic.startWrite()
            stream.write(blob)
            stream.fd.sync()
            atomic.finishWrite(stream)
            stream = null
        } catch (error: Exception) {
            stream?.let { atomic.failWrite(it) }
            throw error
        }
    }

    fun load(context: Context, maxAgeMs: Long = MAX_AGE_MS): List<Pair<Server, Int>>? {
        return try {
            val atomic = AtomicFile(File(context.filesDir, FILE_NAME))
            val blob = atomic.openRead().use { input -> input.readBytes() }
            if (blob.size !in 34..MAX_BYTES) return null
            val buffer = ByteBuffer.wrap(blob)
            if (buffer.int != MAGIC) return null
            val ivLength = buffer.get().toInt() and 0xff
            if (ivLength != 12 || buffer.remaining() < ivLength + 16) return null
            val iv = ByteArray(ivLength).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val json = JSONObject(String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8))
            if (json.optInt("version") != 1 || !json.optBoolean("verified", false)) return null
            val now = System.currentTimeMillis()
            val savedAt = json.optLong("savedAt", 0L)
            if (savedAt <= 0L || now - savedAt > maxAgeMs || savedAt > now + 60_000L) return null
            val rows = json.optJSONArray("entries") ?: return null
            val result = (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val raw = row.optString("link").trim()
                if (raw.isEmpty()) return@mapNotNull null
                LinkParser.parse("POOL", raw)?.let { it to row.optInt("ping", 0).coerceAtLeast(0) }
            }.distinctBy { it.first.id }.take(MAX_POOL_SIZE)
            result.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try { AtomicFile(File(context.filesDir, FILE_NAME)).delete() } catch (_: Exception) {}
    }
}
