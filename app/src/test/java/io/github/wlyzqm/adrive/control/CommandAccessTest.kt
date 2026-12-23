package io.github.wlyzqm.adrive.control

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommandAccessTest {
    @Test fun noImplicitPermissionFromBackendOrPairing() {
        for (backend in listOf("accessibility", "shizuku", "root")) {
            val disabled = CommandAccess(backend, false)
            assertTrue(disabled.capabilities.isEmpty())
            assertThrows(IllegalStateException::class.java) { disabled.authorize(false) }
        }
        val accessibility = CommandAccess("accessibility", true)
        assertTrue(accessibility.capabilities.isEmpty())
        assertThrows(IllegalStateException::class.java) { accessibility.authorize(false) }
        val shizuku = CommandAccess("shizuku", true)
        assertEquals(listOf("command"), shizuku.capabilities)
        assertTrue(shizuku.authorize(false))
        assertThrows(IllegalStateException::class.java) { shizuku.authorize(true) }
    }

    @Test fun onlyTheCurrentRequestCanEnableRootAndOnlyUntilRelease() {
        val access = CommandAccess("root", true)
        assertEquals(listOf("command", "root_command"), access.capabilities)
        assertTrue(access.authorize(false))
        assertFalse(access.decide(0L, true))
        assertFalse(access.authorize(true))
        val id = access.requestId
        assertEquals("pending", access.state)
        assertThrows(IllegalStateException::class.java) { access.checkInteractive() }
        assertThrows(IllegalStateException::class.java) { access.authorize(false) }
        assertThrows(IllegalStateException::class.java) { access.authorize(true) }
        assertFalse(access.decide(id + 1, true))
        assertTrue(access.decide(id, true))
        assertFalse(access.decide(id, false))
        repeat(3) { assertTrue(access.authorize(true)) }
        access.close()
        assertEquals("off", access.state)
        assertThrows(IllegalStateException::class.java) { access.authorize(true) }
        val reconnect = CommandAccess("root", true)
        assertFalse(reconnect.decide(id, true))
        assertFalse(reconnect.authorize(true))
        reconnect.close()
        assertFalse(reconnect.decide(reconnect.requestId, true))
    }

    @Test fun rejectionRevocationAndTimeoutCannotBeRetriedOrRemembered() {
        for (outcome in listOf("rejected", "revoked", "expired")) {
            var time = 73L
            val access = CommandAccess("root", true) { time }
            assertFalse(access.authorize(true))
            val id = access.requestId
            if (outcome == "expired") time += 60_000_000_000L
            assertTrue(access.decide(id, outcome != "rejected"))
            if (outcome == "revoked") {
                assertFalse(access.revoke(id - 1))
                assertTrue(access.revoke(id))
            }
            assertEquals("denied", access.state)
            assertFalse(access.decide(id, true))
            assertThrows(IllegalStateException::class.java) { access.authorize(true) }
            assertTrue(access.authorize(false))
        }
    }

    @Test fun argumentsAreStrictAndUseLowerPrivilegeByDefault() {
        val args = JSONObject("""{"argv":["id","-u"]}""")
        assertFalse(DeviceInvocation(args).elevated)
        assertTrue(DeviceInvocation(args.put("privilege", "root")).elevated)
        assertThrows(IllegalStateException::class.java) { DeviceInvocation(args.put("privilege", 1)) }
        assertThrows(IllegalArgumentException::class.java) { DeviceInvocation(args.put("root", true)) }
        assertThrows(IllegalStateException::class.java) {
            DeviceInvocation(JSONObject("""{"argv":["id",123]}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceInvocation(JSONObject("""{"argv":["am","force-stop","org.example.app"]}"""))
        }
        DeviceRunner().use { runner ->
            assertThrows(IllegalStateException::class.java) {
                runner.run(listOf("id"), elevated = true, shellService = false)
            }
        }
    }

    @Test fun largeOutputsAreBoundedAndDrained() {
        val bytes = "a".repeat(70_000).byteInputStream()
        val (output, truncated) = commandOutput(bytes)
        assertEquals(32 * 1024, output.length)
        assertTrue(truncated)
        assertEquals(-1, bytes.read())
        assertEquals("中文" to false, commandOutput("中文".byteInputStream(), 6))
    }
}
