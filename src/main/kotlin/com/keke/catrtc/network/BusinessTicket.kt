package com.keke.catrtc.network

import org.json.JSONObject
import org.json.JSONTokener
import java.util.Base64

// Untrusted routing hints only. The gateway verifies signatures and decides permissions.
// Avoid data class toString/copy and never attach parser errors containing raw credentials.
internal class BusinessTicket private constructor(
    val uid: String,
    val room: String,
    val scene: String,
    private val expires: Long,
    private val raw: String
) {
    fun value(uid: String, room: String): String {
        require(uid == this.uid && room == this.room) { "Mismatched business ticket scope" }
        check(expires > System.currentTimeMillis() / 1000) { "Business ticket expired" }
        return raw
    }

    companion object {
        private fun decode(segment: String): ByteArray {
            val bytes = Base64.getUrlDecoder().decode(segment)
            require(bytes.isNotEmpty() && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == segment)
            return bytes
        }

        private fun json(segment: String): JSONObject {
            val reader = JSONTokener(decode(segment).decodeToString(throwOnInvalidSequence = true))
            val value = reader.nextValue() as JSONObject
            require(reader.nextClean() == '\u0000')
            return value
        }

        private fun JSONObject.seconds(name: String): Long = when (val n = opt(name)) {
            is Int -> n.toLong()
            is Long -> n
            else -> throw IllegalArgumentException()
        }

        private fun JSONObject.id(name: String, limit: Int, reserved: String): String {
            val value = opt(name) as String
            require(value.isNotBlank() && value.trim() == value && !value.startsWith(reserved) &&
                value.none(Char::isISOControl) && value.encodeToByteArray(throwOnInvalidSequence = true).size <= limit)
            return value
        }

        fun read(appId: String, token: String): BusinessTicket? {
            if (token.length !in 1..4096) return null
            return try {
                val parts = token.split('.', limit = 4)
                require(parts.size == 3 && decode(parts[2]).size == 32)
                val header = json(parts[0])
                require(header.opt("alg") == "HS256" && header.opt("typ") == "JWT")
                val claims = json(parts[1])
                require(claims.opt("iss") == appId && claims.opt("aud") == "catrtc-join")
                require(!claims.has("video") && !claims.has("app_id"))
                require(claims.opt("can_publish") is Boolean && claims.opt("can_subscribe") is Boolean)
                val scene = claims.opt("scene") as String
                require(scene == "party_voice" || scene == "1v1_voice")
                val now = System.currentTimeMillis() / 1000
                val issued = claims.seconds("iat")
                val expires = claims.seconds("exp")
                require(issued in 1..now + 5 && expires > now && expires - issued in 1..3600)
                if (claims.has("nbf")) require(claims.seconds("nbf") in 0..now)
                BusinessTicket(claims.id("sub", 128, "catrtc-worker-"), claims.id("room_id", 72, "ca17."),
                    scene, expires, token)
            } catch (_: Exception) {
                null
            }
        }
    }
}
