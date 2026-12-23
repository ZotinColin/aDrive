package io.github.wlyzqm.adrive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val backends = setOf("accessibility", "shizuku", "root")

internal data class SavedPair(
    val code: String,
    val trustedBackend: String?,
    val name: String = "",
    val host: String = "",
    val port: Int = 7878,
    val passive: Boolean = false
) {
    fun trusts(code: String, backend: String): Boolean =
        Pairing.valid(code) && this.code == code && backend in backends && trustedBackend == backend

    override fun toString() = "SavedPair(<redacted>)"
}

/** Shared by the activity and session service. Call on IO. */
internal class PairStore(
    private val file: File,
    private val keys: Keys,
    private val legacyEndpoint: (SavedPair) -> SavedPair = { it }
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "pair.v1"), AndroidKeys, { pair ->
        val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        pair.copy(host = prefs.getString("host", "").orEmpty(),
            port = prefs.getString("port", null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 7878,
            passive = prefs.getBoolean("passive", false))
    })

    private companion object {
        val lock = Any()
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val MAX_BYTES = 1024 * 1024
        // The longest v1 plaintext was a 45-character code followed by LF and "accessibility".
        const val MAX_V1 = IV_SIZE + 45 + 1 + 13 + 16
        const val VERSION: Byte = 2
    }

    fun all(): List<SavedPair> = synchronized(lock) {
        try {
            read().second
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Only an explicit approval may grant trust. UI snapshots can be stale.
    fun save(pair: SavedPair, approvedBackend: String? = null) = update { pairs ->
        val old = pairs.firstOrNull { it.code == pair.code }
        val latest = pair.copy(trustedBackend = approvedBackend ?: old?.trustedBackend)
        validate(latest)
        listOf(latest) + pairs.filterNot { it.code == pair.code }
    }

    fun revoke(code: String) = update { pairs ->
        pairs.map { if (it.code == code) it.copy(trustedBackend = null) else it }
    }

    fun forget(code: String) = update { pairs -> pairs.filterNot { it.code == code } }

    fun rename(code: String, name: String) = update { pairs ->
        pairs.map { if (it.code == code) it.copy(name = name) else it }
    }

    private fun validate(pair: SavedPair) {
        require(Pairing.valid(pair.code) && pair.port in 1..65535)
        require(pair.trustedBackend == null || pair.trustedBackend in backends)
    }

    private fun update(change: (List<SavedPair>) -> List<SavedPair>) {
        synchronized(lock) {
            try {
                val (slot, previous) = read()
                val next = change(previous)
                if (next == previous) return
                if (next.isEmpty()) {
                    Files.deleteIfExists(file.toPath())
                } else {
                    write(1 - slot, next)
                }
                // A copy of the old ciphertext must not restore revoked trust.
                keys.delete(slot)
            } catch (_: Exception) {
                throw IOException("无法更新已配对的 Agent")
            }
        }
    }

    private fun read(): Pair<Int, List<SavedPair>> {
        if (!file.exists() || file.length() !in 29L..MAX_BYTES.toLong()) return 0 to emptyList()
        val bytes = file.readBytes()
        val legacy = bytes.size <= MAX_V1
        val offset = if (legacy) 0 else 2
        if (!legacy && (bytes[0] != VERSION || bytes[1].toInt() !in 0..1)) return 0 to emptyList()
        val slot = if (legacy) 0 else bytes[1].toInt()
        val key = keys.current(slot) ?: return slot to emptyList()
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, offset, IV_SIZE))
        if (!legacy) cipher.updateAAD(bytes, 0, offset)
        val data = try {
            val start = offset + IV_SIZE
            cipher.doFinal(bytes, start, bytes.size - start)
        } catch (_: AEADBadTagException) {
            return slot to emptyList()
        }
        val pairs = if (legacy) {
            val old = data.decodeToString()
            listOf(legacyEndpoint(SavedPair(old.substringBefore('\n'), old.substringAfter('\n').ifEmpty { null })))
        } else {
            DataInputStream(data.inputStream()).use { input ->
                buildList {
                    while (input.available() > 0) {
                        add(SavedPair(input.readUTF(), input.readUTF().ifEmpty { null },
                            input.readUTF(), input.readUTF(), input.readInt(), input.readBoolean()))
                    }
                }
            }
        }
        pairs.forEach(::validate)
        return slot to pairs
    }

    // Rotate between two Keystore aliases. The old record stays readable until
    // the complete encrypted replacement is ready for a same-directory rename.
    private fun write(slot: Int, pairs: List<SavedPair>) {
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { output ->
            for (pair in pairs) {
                output.writeUTF(pair.code)
                output.writeUTF(pair.trustedBackend.orEmpty())
                output.writeUTF(pair.name)
                output.writeUTF(pair.host)
                output.writeInt(pair.port)
                output.writeBoolean(pair.passive)
            }
        }
        val header = byteArrayOf(VERSION, slot.toByte())
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, keys.generate(slot))
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        cipher.updateAAD(header)
        val encrypted = cipher.doFinal(data.toByteArray())
        require(header.size + iv.size + encrypted.size <= MAX_BYTES)
        val temporary = File(file.parentFile, file.name + ".new")
        try {
            temporary.outputStream().use {
                it.write(header)
                it.write(iv)
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    internal interface Keys {
        fun current(slot: Int): SecretKey?
        fun generate(slot: Int): SecretKey
        fun delete(slot: Int)
    }

    private object AndroidKeys : Keys {
        private const val PROVIDER = "AndroidKeyStore"
        private fun alias(slot: Int) = if (slot == 0) "adrive.pair.v1" else "adrive.pair.v2"
        private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

        override fun current(slot: Int) = store().getKey(alias(slot), null) as? SecretKey
        override fun delete(slot: Int) = store().deleteEntry(alias(slot))

        override fun generate(slot: Int): SecretKey {
            val spec = KeyGenParameterSpec.Builder(
                alias(slot), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(spec)
                generateKey()
            }
        }
    }
}
