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

private val oldModes = listOf("accessibility", "shizuku", "root")

internal data class SavedPair(
    val code: String,
    val trusted: Boolean = false,
    val name: String = "",
    val host: String = "",
    val port: Int = 7878,
    val passive: Boolean = false,
    val lastConnected: Boolean = false
) {
    fun trusts(code: String): Boolean = trusted && this.code == code && Pairing.valid(code)

    override fun toString() = "SavedPair(<redacted>)"
}

/** Shared by the activity and session service. Call on IO. */
internal class PairStore(
    private val file: File,
    private val keys: Keys,
    private val legacyMode: () -> String? = { null },
    private val legacyEndpoint: (SavedPair) -> SavedPair = { it }
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "pair.v1"), AndroidKeys, {
        // Keep the original choice even if migration is interrupted and retried after a mode change.
        val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        val key = "modeBeforePairV3"
        if (!prefs.contains(key)) {
            check(prefs.edit().putInt(key, prefs.getInt("mode", -1)).commit())
        }
        oldModes.getOrNull(prefs.getInt(key, -1))
    }, { pair ->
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
        const val VERSION: Byte = 3
    }

    private class Snapshot(
        val slot: Int = 0,
        val pairs: List<SavedPair> = emptyList(),
        val legacy: Boolean = false
    )

    fun all(): List<SavedPair> = synchronized(lock) {
        try {
            val snapshot = read()
            // Never expose legacy trust until its one-time conversion has committed.
            if (snapshot.legacy) replace(snapshot.slot, snapshot.pairs)
            snapshot.pairs
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Editing or selecting an Agent does not establish a successful connection.
    fun save(pair: SavedPair) = update { pairs ->
        validate(pair)
        val old = pairs.firstOrNull { it.code == pair.code }
        val latest = pair.copy(trusted = old?.trusted == true, lastConnected = old?.lastConnected == true)
        listOf(latest) + pairs.filterNot { it.code == pair.code }
    }

    // Promote a short-lived invitation only after the pinned Bridge accepts it.
    // Trust belongs to the complete persistent identity, never the invitation.
    fun online(pair: SavedPair, code: String): SavedPair {
        var accepted = pair.copy(code = code, trusted = false, lastConnected = true)
        update { pairs ->
            validate(accepted)
            val old = pairs.find { it.code == code }
            if (old != null) {
                accepted = accepted.copy(name = old.name.ifBlank { pair.name }, trusted = old.trusts(code))
            }
            listOf(accepted) + pairs.filterNot { it.code == pair.code || it.code == code }.map {
                if (it.lastConnected) it.copy(lastConnected = false) else it
            }
        }
        return accepted
    }

    fun connected(pair: SavedPair, trust: Boolean) = update { pairs ->
        validate(pair)
        listOf(pair.copy(trusted = trust, lastConnected = true)) +
            pairs.filterNot { it.code == pair.code }.map {
                if (it.lastConnected) it.copy(lastConnected = false) else it
            }
    }

    fun revoke(code: String) = update { pairs ->
        pairs.map { if (it.code == code) it.copy(trusted = false) else it }
    }

    fun forget(code: String) = update { pairs -> pairs.filterNot { it.code == code } }

    fun rename(code: String, name: String) = update { pairs ->
        pairs.map { if (it.code == code) it.copy(name = name) else it }
    }

    private fun validate(pair: SavedPair) {
        require(Pairing.valid(pair.code) && pair.port in 1..65535)
    }

    private fun update(change: (List<SavedPair>) -> List<SavedPair>) {
        synchronized(lock) {
            try {
                val snapshot = read()
                val next = change(snapshot.pairs)
                if (snapshot.legacy || next != snapshot.pairs) replace(snapshot.slot, next)
            } catch (_: Exception) {
                throw IOException("无法更新已配对的 Agent")
            }
        }
    }

    private fun replace(slot: Int, pairs: List<SavedPair>) {
        if (pairs.isEmpty()) Files.deleteIfExists(file.toPath()) else write(1 - slot, pairs)
        // A copy of the old ciphertext must not restore revoked trust.
        keys.delete(slot)
    }

    private fun read(): Snapshot {
        if (!file.exists() || file.length() !in 29L..MAX_BYTES.toLong()) return Snapshot()
        val bytes = file.readBytes()
        val single = bytes.size <= MAX_V1
        val offset = if (single) 0 else 2
        val version = if (single) 1 else bytes[0].toInt()
        val slot = if (single) 0 else bytes[1].toInt()
        if (!single && (version !in 2..VERSION.toInt() || slot !in 0..1)) return Snapshot()
        val legacy = version < VERSION.toInt()
        val mode = if (legacy) legacyMode()?.takeIf { it in oldModes } else null
        val key = keys.current(slot) ?: return Snapshot(slot)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, offset, IV_SIZE))
        if (!single) cipher.updateAAD(bytes, 0, offset)
        val data = try {
            val start = offset + IV_SIZE
            cipher.doFinal(bytes, start, bytes.size - start)
        } catch (_: AEADBadTagException) {
            return Snapshot(slot)
        }
        val pairs = if (single) {
            val old = data.decodeToString()
            val pair = legacyEndpoint(SavedPair(old.substringBefore('\n')))
            listOf(pair.copy(trusted = old.substringAfter('\n', "") == mode))
        } else {
            DataInputStream(data.inputStream()).use { input ->
                buildList<SavedPair> {
                    while (input.available() > 0) {
                        val code = input.readUTF()
                        val trusted = if (legacy) input.readUTF() == mode else input.readBoolean()
                        add(SavedPair(code, trusted, input.readUTF(), input.readUTF(), input.readInt(),
                            input.readBoolean(), !legacy && input.readBoolean()))
                    }
                }
            }
        }
        pairs.forEach(::validate)
        if (!legacy) {
            require(pairs.count { it.lastConnected } <= 1)
            return Snapshot(slot, pairs)
        }
        // Older versions also reordered on edits. A recent item alone is insufficient.
        val migrated = pairs.mapIndexed { index, pair ->
            val endpoint = pair.passive || (pair.host.isNotBlank() && '/' !in pair.host && pair.host.none(Char::isWhitespace))
            pair.copy(lastConnected = index == 0 && pair.trusted && endpoint)
        }
        return Snapshot(slot, migrated, legacy = true)
    }

    // Rotate between two Keystore aliases. The old record stays readable until
    // the complete encrypted replacement is ready for a same-directory rename.
    private fun write(slot: Int, pairs: List<SavedPair>) {
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { output ->
            for (pair in pairs) {
                output.writeUTF(pair.code)
                output.writeBoolean(pair.trusted)
                output.writeUTF(pair.name)
                output.writeUTF(pair.host)
                output.writeInt(pair.port)
                output.writeBoolean(pair.passive)
                output.writeBoolean(pair.lastConnected)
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
