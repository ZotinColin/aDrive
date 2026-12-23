package io.github.wlyzqm.adrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PairStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val code = "A".repeat(22) + "." + "A".repeat(22)
    private val first = SavedPair(code, "accessibility", "笔记本", "laptop.local", 7900)
    // Same certificate pin, different token. They must be managed independently.
    private val second = SavedPair(code.dropLast(1) + "Q", "root", "主机", "192.0.2.1", 7878, true)
    private val file get() = File(directory.root, "pair.v1")
    private val keys = TestKeys()
    private val store get() = PairStore(file, keys)

    @Test fun trustRequiresTheSameValidCodeAndBackend() {
        assertTrue(first.trusts(code, "accessibility"))
        assertFalse(first.trusts(code, "shizuku"))
        assertFalse(first.trusts(code, "root"))
        assertFalse(first.trusts("B" + code.drop(1), "accessibility"))
        assertFalse(first.trusts(second.code, "accessibility"))
        assertFalse(SavedPair(code, null).trusts(code, "accessibility"))
        assertFalse(SavedPair("invalid", "root").trusts("invalid", "root"))
        assertFalse(SavedPair(code, "other").trusts(code, "other"))
        assertFalse(first.toString().contains(code))
    }

    @Test fun managesAgentsIndependentlyInRecentOrder() {
        assertTrue(store.all().isEmpty())
        store.save(first, "accessibility")
        store.save(second, "root")
        assertEquals(listOf(second, first), store.all())
        val text = file.readBytes().decodeToString()
        for (pair in listOf(first, second)) {
            assertFalse(text.contains(pair.code))
            assertFalse(text.contains(pair.name))
            assertFalse(text.contains(pair.host))
        }
        store.rename(first.code, "开发机")
        store.revoke(second.code)
        val renamed = first.copy(name = "开发机")
        val revoked = second.copy(trustedBackend = null)
        assertEquals(listOf(revoked, renamed), store.all())
        store.save(renamed.copy(port = 7930))
        assertEquals(listOf(renamed.copy(port = 7930), revoked), store.all())
        store.forget(code.substringBefore('.'))
        assertEquals(2, store.all().size)
        store.forget(code)
        assertEquals(listOf(revoked), store.all())
        store.forget(second.code)
        assertTrue(store.all().isEmpty())
        assertFalse(file.exists())
        assertTrue(keys.values.isEmpty())
    }

    @Test fun metadataChangesCannotGrantOrRestoreTrust() {
        store.save(first)
        assertNull(store.all().single().trustedBackend)
        store.save(first, "shizuku")
        store.save(first.copy(port = 7901))
        assertEquals("shizuku", store.all().single().trustedBackend)
        store.revoke(code)
        store.save(first)
        assertNull(store.all().single().trustedBackend)
        store.forget(code)
        store.save(first)
        assertNull(store.all().single().trustedBackend)
    }

    @Test fun migratesOriginalSinglePairAndPreservesBackend() {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.generate(0))
        val legacy = cipher.iv + cipher.doFinal((code + "\naccessibility").encodeToByteArray())
        file.writeBytes(legacy)
        val migrated = SavedPair(code, "accessibility", host = "old.local", port = 7910)
        val store = PairStore(file, keys) { it.copy(host = "old.local", port = 7910) }
        assertEquals(listOf(migrated), store.all())
        store.save(second, "root")
        assertEquals(listOf(second, migrated), store.all())
        store.revoke(code)
        assertNull(store.all().last().trustedBackend)
        file.writeBytes(legacy)
        assertTrue(store.all().isEmpty())
    }

    @Test fun revokingTrustKeepsCodeAndInvalidatesOldFile() {
        store.save(SavedPair(code, null), "shizuku")
        val old = file.readBytes()
        store.revoke(code)
        assertEquals(listOf(SavedPair(code, null)), store.all())
        file.writeBytes(old)
        assertTrue(store.all().isEmpty())
    }

    @Test fun keyFailureIsReportedWithoutErasingOtherAgents() {
        store.save(first, "accessibility")
        store.save(second, "root")
        keys.failGeneration = true
        val failure = assertThrows(IOException::class.java) { store.revoke(first.code) }
        assertFalse(failure.toString().contains(first.code))
        assertEquals(listOf(second, first), store.all())
        keys.failGeneration = false
        store.revoke(first.code)
        assertEquals(listOf(second, first.copy(trustedBackend = null)), store.all())
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertTrue(store.all().isEmpty())
    }

    private class TestKeys : PairStore.Keys {
        var failGeneration = false
        val values = mutableMapOf<Int, SecretKey>()
        override fun current(slot: Int) = values[slot]
        override fun delete(slot: Int) { values.remove(slot) }
        override fun generate(slot: Int): SecretKey {
            check(!failGeneration)
            return KeyGenerator.getInstance("AES").generateKey().also { values[slot] = it }
        }
    }
}
