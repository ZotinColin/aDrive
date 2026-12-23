package io.github.wlyzqm.adrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PairStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val code = "A".repeat(22) + "." + "A".repeat(22)
    private val first = SavedPair(code, name = "笔记本", host = "laptop.local", port = 7900)
    // Same certificate pin, different token. They must be managed independently.
    private val second = SavedPair(code.dropLast(1) + "Q", name = "主机", passive = true)
    private val file get() = File(directory.root, "pair.v1")
    private val keys = TestKeys()
    private val store get() = PairStore(file, keys)

    @Test fun trustRequiresTheSameValidIdentity() {
        val approved = first.copy(trusted = true)
        assertTrue(approved.trusts(code))
        assertFalse(approved.trusts("B" + code.drop(1)))
        assertFalse(approved.trusts(second.code))
        assertFalse(first.trusts(code))
        assertFalse(SavedPair("invalid", trusted = true).trusts("invalid"))
        assertFalse(approved.toString().contains(code))
    }

    @Test fun invitationMergesOnlyIntoTheAuthenticatedIdentity() {
        store.connected(first, trust = true)
        store.save(second)
        val accepted = store.online(second, first.code)
        assertEquals(second.copy(code = first.code, name = first.name, trusted = true, lastConnected = true), accepted)
        assertEquals(listOf(accepted), store.all())
        store.revoke(first.code)
        assertFalse(store.online(accepted, first.code).trusted)
        store.connected(second, trust = true)
        val newCode = first.code.dropLast(1) + "g"
        val newIdentity = store.online(second.copy(trusted = true), newCode)
        assertFalse(newIdentity.trusted)
        assertEquals(listOf(newIdentity, accepted.copy(trusted = false, lastConnected = false)), store.all())
    }

    @Test fun onlySuccessfulConnectionsSelectTheStartupTarget() {
        assertTrue(store.all().isEmpty())
        store.save(first.copy(trusted = true, lastConnected = true))
        assertEquals(listOf(first), store.all())
        store.connected(first, trust = true)
        val connected = first.copy(trusted = true, lastConnected = true)
        store.save(second.copy(trusted = true, lastConnected = true))
        assertEquals(listOf(second, connected), store.all())
        store.rename(second.code, "开发机")
        assertEquals(connected, store.all().single { it.lastConnected })
        store.save(first.copy(port = 7930))
        assertEquals(connected.copy(port = 7930), store.all().single { it.lastConnected })
        store.connected(second, trust = false)
        assertEquals(second.copy(lastConnected = true), store.all().single { it.lastConnected })
        assertTrue(store.all().single { it.code == code }.trusted)
        store.forget(code.substringBefore('.'))
        assertEquals(2, store.all().size)
        store.forget(second.code)
        assertEquals(listOf(first.copy(port = 7930, trusted = true)), store.all())
        store.forget(code)
        assertTrue(store.all().isEmpty())
        assertFalse(file.exists())
        assertTrue(keys.values.isEmpty())
    }

    @Test fun metadataChangesCannotGrantOrRestoreTrustOrSuccess() {
        store.connected(first, trust = true)
        val stale = store.all().single()
        store.revoke(code)
        store.save(stale)
        assertEquals(first.copy(lastConnected = true), store.all().single())
        store.connected(stale, trust = false)
        assertFalse(store.all().single().trusted)
        store.forget(code)
        store.save(stale)
        assertEquals(first, store.all().single())
    }

    @Test fun encryptedSnapshotRejectsOldFilesAfterRevocation() {
        store.connected(first, trust = true)
        store.connected(second, trust = true)
        val old = file.readBytes()
        val text = old.decodeToString()
        for (pair in listOf(first, second)) {
            assertFalse(text.contains(pair.code))
            assertFalse(text.contains(pair.name))
        }
        assertFalse(text.contains(first.host))
        store.revoke(first.code)
        assertEquals(listOf(second.copy(trusted = true, lastConnected = true), first), store.all())
        file.writeBytes(old)
        assertTrue(store.all().isEmpty())
    }

    @Test fun migratesSinglePairWithItsEndpointOnlyOnce() {
        val original = writeLegacy((code + "\naccessibility").encodeToByteArray())
        val old = PairStore(file, keys, legacyMode = { "accessibility" }) {
            it.copy(host = first.host, port = first.port)
        }
        val migrated = first.copy(name = "", trusted = true, lastConnected = true)
        assertEquals(listOf(migrated), old.all())
        assertEquals(3, file.readBytes()[0].toInt())
        assertEquals(listOf(migrated), PairStore(file, keys, legacyMode = { "root" }).all())
        file.writeBytes(original)
        assertTrue(store.all().isEmpty())
    }

    @Test fun migratesOnlyMatchingTrustAndNeverRevivesItOnModeChanges() {
        writeV2(first to "root", second to "shizuku")
        val old = PairStore(file, keys, legacyMode = { "shizuku" })
        // The first record was just edited. Do not promote the second by guessing.
        val migrated = listOf(first, second.copy(trusted = true))
        assertEquals(migrated, old.all())
        assertEquals(migrated, PairStore(file, keys, legacyMode = { "root" }).all())
        store.revoke(second.code)
        assertEquals(listOf(first, second), old.all())
    }

    @Test fun migrationRequiresEvidenceForStartupAndNeverUsesAnUnknownMode() {
        writeV2(second to "shizuku", first to "")
        val old = PairStore(file, keys, legacyMode = { "shizuku" })
        assertEquals(second.copy(trusted = true, lastConnected = true), old.all().first())
        writeV2(first.copy(host = "") to "shizuku")
        assertEquals(first.copy(host = "", trusted = true), old.all().single())
        writeV2(second to "root")
        assertEquals(second, store.all().single())
    }

    @Test fun failedMigrationDoesNotExposeUncommittedTrust() {
        writeV2(first to "root")
        val old = PairStore(file, keys, legacyMode = { "root" })
        keys.failGeneration = true
        assertTrue(old.all().isEmpty())
        assertEquals(2, file.readBytes()[0].toInt())
        keys.failGeneration = false
        old.save(second.copy(lastConnected = true))
        assertEquals(listOf(second, first.copy(trusted = true, lastConnected = true)), store.all())
    }

    @Test fun failedWritesDoNotEraseOtherAgents() {
        store.connected(first, trust = true)
        store.connected(second, trust = true)
        keys.failGeneration = true
        val failure = assertThrows(IOException::class.java) { store.revoke(first.code) }
        assertFalse(failure.toString().contains(first.code))
        assertEquals(listOf(second.copy(trusted = true, lastConnected = true), first.copy(trusted = true)), store.all())
        keys.failGeneration = false
        store.revoke(first.code)
        assertFalse(store.all().last().trusted)
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertTrue(store.all().isEmpty())
    }

    private fun writeV2(vararg pairs: Pair<SavedPair, String>) {
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { output ->
            for ((pair, backend) in pairs) {
                output.writeUTF(pair.code)
                output.writeUTF(backend)
                output.writeUTF(pair.name)
                output.writeUTF(pair.host)
                output.writeInt(pair.port)
                output.writeBoolean(pair.passive)
            }
        }
        writeLegacy(data.toByteArray(), byteArrayOf(2, 0))
    }

    private fun writeLegacy(data: ByteArray, header: ByteArray = byteArrayOf()): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.generate(0))
        if (header.isNotEmpty()) cipher.updateAAD(header)
        val bytes = header + cipher.iv + cipher.doFinal(data)
        file.writeBytes(bytes)
        return bytes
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
