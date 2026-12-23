package io.github.wlyzqm.adrive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val backends = setOf("accessibility", "shizuku", "root")

internal class SavedPair(val code: String, val trustedBackend: String?) {
    fun trusts(code: String, backend: String): Boolean =
        Pairing.valid(code) && this.code == code && backend in backends && trustedBackend == backend
}

/** One phone-local record, shared by the activity and session service. Use on IO. */
internal class PairStore(private val file: File, private val keys: Keys) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "pair.v1"), AndroidKeys)

    private companion object {
        val lock = Any()
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }

    fun load(): SavedPair? = synchronized(lock) {
        if (!file.exists()) return@synchronized null
        try {
            require(file.length() in 29L..128L)
            val bytes = file.readBytes()
            val cipher = Cipher.getInstance(CIPHER)
            val key = checkNotNull(keys.current())
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_SIZE))
            val record = cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE).decodeToString()
            val code = record.substringBefore('\n')
            val backend = record.substringAfter('\n').ifEmpty { null }
            require(Pairing.valid(code) && (backend == null || backend in backends))
            SavedPair(code, backend)
        } catch (_: Exception) {
            clear()
            null
        }
    }

    fun save(code: String, trustedBackend: String?) {
        synchronized(lock) {
            // Revoke first. A failed write or a restored older file must never re-enable trust.
            clear()
            if (!Pairing.valid(code) || (trustedBackend != null && trustedBackend !in backends)) return
            try {
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(Cipher.ENCRYPT_MODE, keys.generate())
                val iv = cipher.iv
                check(iv.size == IV_SIZE)
                val encrypted = cipher.doFinal((code + "\n" + trustedBackend.orEmpty()).encodeToByteArray())
                file.outputStream().use {
                    it.write(iv)
                    it.write(encrypted)
                    it.fd.sync()
                }
            } catch (_: Exception) {
                clear()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            runCatching { file.delete() }
            runCatching { keys.delete() }
        }
    }

    internal interface Keys {
        fun current(): SecretKey?
        fun generate(): SecretKey
        fun delete()
    }

    private object AndroidKeys : Keys {
        private const val ALIAS = "adrive.pair.v1"
        private const val PROVIDER = "AndroidKeyStore"
        private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

        override fun current() = store().getKey(ALIAS, null) as? SecretKey
        override fun delete() = store().deleteEntry(ALIAS)

        override fun generate(): SecretKey {
            val spec = KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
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
