package io.github.wlyzqm.adrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PairStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val code = "A".repeat(22) + "." + "A".repeat(22)

    @Test fun trustRequiresTheSameValidCodeAndBackend() {
        val pair = SavedPair(code, "accessibility")
        assertTrue(pair.trusts(code, "accessibility"))
        assertFalse(pair.trusts(code, "shizuku"))
        assertFalse(pair.trusts(code, "root"))
        assertFalse(pair.trusts("B" + code.drop(1), "accessibility"))
        assertFalse(pair.trusts(code.dropLast(1) + "Q", "accessibility"))
        assertFalse(SavedPair(code, null).trusts(code, "accessibility"))
        assertFalse(SavedPair("invalid", "root").trusts("invalid", "root"))
        assertFalse(SavedPair(code, "other").trusts(code, "other"))
    }

    @Test fun revokingTrustKeepsCodeAndInvalidatesOldFile() {
        val file = directory.newFile()
        val keys = TestKeys()
        val store = PairStore(file, keys)
        store.save(code, "shizuku")
        assertTrue(PairStore(file, keys).load()!!.trusts(code, "shizuku"))
        val old = file.readBytes()
        assertFalse(old.decodeToString().contains(code))
        store.save(code, null)
        assertEquals(code, store.load()!!.code)
        assertNull(store.load()!!.trustedBackend)
        file.writeBytes(old)
        assertNull(store.load())
    }

    @Test fun keyFailureOrCorruptedRecordNeverRestoresTrust() {
        val file = directory.newFile()
        val keys = TestKeys()
        val store = PairStore(file, keys)
        store.save(code, "root")
        keys.failGeneration = true
        store.save(code, null)
        assertNull(store.load())
        assertFalse(file.exists())
        keys.failGeneration = false
        store.save(code, "root")
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertNull(store.load())
        store.save(code, "root")
        store.clear()
        assertNull(keys.current())
        assertNull(store.load())
    }

    private class TestKeys : PairStore.Keys {
        var failGeneration = false
        private var key: SecretKey? = null
        override fun current() = key
        override fun delete() { key = null }
        override fun generate(): SecretKey {
            check(!failGeneration)
            return KeyGenerator.getInstance("AES").generateKey().also { key = it }
        }
    }
}
