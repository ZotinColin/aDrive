package io.github.wlyzqm.adrive

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PairingOfferTest {
    private val code = "A".repeat(22) + "." + "Q".repeat(22)
    private val saved = SavedPair(code, trusted = true, name = "开发机", host = "old.local", lastConnected = true)
    private fun message() = JSONObject().put("v", 2).put("code", code).put("name", "Work Station")
        .put("mode", "active").put("host", "bridge.local").put("port", 7900)

    @Test fun prefillDoesNotChangeIdentityOrImportTrust() {
        val payload = message().put("trusted", true).put("lastConnected", true).toString()
        val imported = pairingOffer(payload, emptyList())!!
        assertEquals(SavedPair(code, name = "Work Station", host = "bridge.local", port = 7900), imported.pair)
        assertFalse(imported.oneTime)
        assertEquals(saved.copy(host = "bridge.local", port = 7900), pairingOffer(payload, listOf(saved))!!.pair)
        assertEquals("2001:db8::1", pairingOffer(message().put("host", "[2001:db8::1]").toString(), emptyList())!!.pair.host)
    }

    @Test fun passiveCanOmitAddressAndLegacyCodesKeepExistingConfiguration() {
        val payload = message().put("mode", "passive").put("host", "").toString()
        val pair = pairingOffer(payload, emptyList())!!.pair
        assertTrue(pair.configured && pair.passive)
        assertEquals(saved, pairingOffer(" $code\n", listOf(saved))!!.pair)
        assertFalse(pairingOffer(code, emptyList())!!.pair.configured)
    }

    @Test fun rejectsMalformedInvitations() {
        for ((key, bad) in listOf("v" to 1, "mode" to "listen", "code" to "invalid", "port" to 0,
            "port" to 65536, "port" to "7878", "host" to "", "host" to "https://example.org",
            "host" to "example.org:123", "name" to "a\nb", "expiresAt" to -1, "expiresAt" to "wrong")) {
            assertNull(key, pairingOffer(message().put(key, bad).toString(), emptyList()))
        }
        assertNull(pairingOffer("{", emptyList()))
        assertNull(pairingOffer(" ".repeat(2048) + code, emptyList()))
    }

    @Test fun temporaryInvitationNeverInheritsTrust() {
        val deadline = 1_900_000_000_000L
        val offer = pairingOffer(message().put("expiresAt", deadline).toString(), listOf(saved))!!
        assertTrue(offer.oneTime)
        assertFalse(offer.expired(deadline - 1))
        assertTrue(offer.expired(deadline))
        assertFalse(offer.pair.trusted || offer.pair.lastConnected)
        assertFalse(offer.toString().contains(code))
    }
}
