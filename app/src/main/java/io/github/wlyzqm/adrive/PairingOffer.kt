package io.github.wlyzqm.adrive

import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

internal val SavedPair.configured: Boolean
    get() = port in 1..65535 && (passive || validBridgeHost(host))

private fun validBridgeHost(host: String): Boolean {
    if (host.length !in 1..253 || host == "0.0.0.0" || host == "::") return false
    if (host.any { it in "/@?#[]" || it.isWhitespace() }) return false
    return try {
        // Use the server-authority parser only. Importing a QR must not perform DNS lookups.
        URI("tcp", null, host, -1, null, null, null).host != null
    } catch (_: URISyntaxException) {
        false
    }
}

/** The ticket, if present, is only held by the editor until the first TLS exchange. */
internal class PairingOffer(val pair: SavedPair, val expiresAt: Long = 0) {
    val oneTime get() = expiresAt != 0L
    fun expired(now: Long = System.currentTimeMillis()) = oneTime && now >= expiresAt
}

internal fun pairingOffer(input: String, saved: List<SavedPair>): PairingOffer? {
    if (input.length !in 1..2048) return null
    val value = input.trim()
    if (!value.startsWith('{')) {
        val code = value.filterNot(Char::isWhitespace)
        if (!Pairing.valid(code)) return null
        return PairingOffer(saved.firstOrNull { it.code == code } ?: SavedPair(code))
    }

    val payload = try {
        JSONObject(value)
    } catch (_: JSONException) {
        return null
    }
    if (payload.opt("v") != 2) return null
    val code = payload.opt("code") as? String ?: return null
    if (!Pairing.valid(code)) return null
    val passive = when (payload.opt("mode")) {
        "active" -> false
        "passive" -> true
        else -> return null
    }
    val host = (payload.opt("host") as? String)?.trim()?.removeSurrounding("[", "]") ?: return null
    if (host.isNotEmpty() && !validBridgeHost(host)) return null
    val port = payload.opt("port") as? Int ?: return null
    val name = (payload.opt("name") as? String)?.trim() ?: return null
    if (name.any(Char::isISOControl)) return null
    val expiresAt = if (payload.has("expiresAt")) {
        (payload.opt("expiresAt") as? Long)?.takeIf { it > 0 } ?: return null
    } else 0L
    val previous = saved.firstOrNull { expiresAt == 0L && it.code == code }
    val source = previous ?: SavedPair(code)
    val pair = source.copy(
        name = source.name.ifBlank { name.take(36) }, passive = passive, host = host, port = port
    )
    return if (pair.configured) PairingOffer(pair, expiresAt) else null
}
