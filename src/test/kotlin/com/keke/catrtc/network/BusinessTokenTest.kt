package com.keke.catrtc.network

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.concurrent.Executors

// Structurally valid synthetic tickets. Only the server can decide whether to accept a signature.
internal fun joinTicket(
    header: String = """{"alg":"HS256","typ":"JWT"}""",
    edit: JSONObject.() -> Unit = {}
): String {
    val now = System.currentTimeMillis() / 1000
    val claims = JSONObject().put("iss", "app10001").put("aud", "catrtc-join")
        .put("sub", "me").put("room_id", "42").put("scene", "party_voice")
        .put("can_publish", false).put("can_subscribe", true)
        .put("iat", now).put("exp", now + 300).apply(edit)
    val encoder = Base64.getUrlEncoder().withoutPadding()
    return listOf(header.toByteArray(), claims.toString().toByteArray(), ByteArray(32))
        .joinToString(".") { encoder.encodeToString(it) }
}

class BusinessTokenTest {
    private val app = "app10001"
    private val origin = "https://gateway.example"
    private fun create(token: String = joinTicket()) = CatGatewayClient.fromBusinessToken(origin, app, token)

    @Test fun bindsUserAndRoomWithoutChangingExistingConstructors() {
        val ticket = joinTicket()
        val client = CatGatewayClient.fromBusinessToken("$origin/", app, ticket)
        assertEquals("me", client.userId)
        assertEquals(app, client.appId)
        assertEquals("42", client.businessRoomId)
        assertFalse(client.toString().contains(ticket))
        val legacy = CatGatewayClient("$origin/path", app, "me") { _, _ -> ticket }
        assertNull(legacy.businessRoomId)
        assertFalse(legacy.updateBusinessToken(ticket))
        assertNull(CatGatewayClient(origin).businessRoomId)
    }

    @Test fun acceptsOnlyAnOriginAndExplicitCleartextOptIn() {
        for (url in listOf("http://localhost", "ftp://invalid", "$origin/x", "$origin//",
            "$origin/%2f", "$origin?secret", "$origin#", "$origin:0", "$origin:65536",
            "$origin:", "https://@host", "https://user:secret@host", "https://bad path")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                CatGatewayClient.fromBusinessToken(url, app, joinTicket())
            }
            assertFalse(failure.toString().contains("secret"))
            assertNull(failure.cause)
        }
        assertEquals("me", CatGatewayClient.fromBusinessToken("http://127.0.0.1:8080", app, joinTicket(), true).userId)
    }

    @Test fun rejectsInvalidTicketsWithoutExposingTheirContents() {
        val token = joinTicket()
        val now = System.currentTimeMillis() / 1000
        val rejected = listOf("Bearer $token", "$token ", "$token.extra", token.dropLast(1),
            "invalid", "a".repeat(4097), joinTicket("""{"alg":"none","typ":"JWT"}"""),
            joinTicket("""{"alg":"HS256"}"""), joinTicket { put("iss", "app10002") },
            joinTicket { put("aud", "admin") }, joinTicket { put("video", JSONObject()) },
            joinTicket { put("app_id", app) }, joinTicket { put("sub", "") },
            joinTicket { put("sub", "catrtc-worker-1") }, joinTicket { put("sub", "x\nme") },
            joinTicket { put("room_id", 42) }, joinTicket { put("room_id", "ca17.hidden") },
            joinTicket { put("room_id", "房".repeat(25)) }, joinTicket { put("scene", "none") },
            joinTicket { put("can_publish", 1) }, joinTicket { put("can_subscribe", "true") },
            joinTicket { remove("can_publish") }, joinTicket { put("iat", now + 60) },
            joinTicket { put("iat", now.toString()) }, joinTicket { put("nbf", now + 60) },
            joinTicket { put("nbf", JSONObject.NULL) }, joinTicket { put("exp", now) },
            joinTicket { put("iat", now + 3).put("exp", now + 3) },
            joinTicket { put("exp", now + .5) }, joinTicket { put("exp", getLong("iat") + 3601) })
        for (bad in rejected) {
            val error = assertThrows(IllegalArgumentException::class.java) { create(bad) }
            assertEquals("Invalid business ticket", error.message)
            assertNull(error.cause)
        }
        val client = create(joinTicket { put("nbf", now - 1).put("exp", getLong("iat") + 3600) })
        assertTrue(client.updateBusinessToken(joinTicket { put("can_subscribe", false) }))
    }

    @Test fun doesNotSendCrossScopeRequestsOrAcceptDevelopmentSeatHints() {
        val gateway = create()
        assertThrows(IllegalArgumentException::class.java) { gateway.fetchRoute("other", "42") }
        assertThrows(IllegalArgumentException::class.java) { gateway.reportFallback("me", "43", 2001, "test") }
        assertThrows(IllegalArgumentException::class.java) { gateway.fetchTokenSession("43") }
        assertThrows(IllegalArgumentException::class.java) { gateway.fetchTokenSession("me", "42", scene = "1v1_voice") }
        assertThrows(IllegalArgumentException::class.java) { gateway.fetchTokenSession("me", "42", developmentSeat = true) }
        assertThrows(IllegalArgumentException::class.java) { gateway.fetchTokenSession("me", "42", isHost = true) }
    }

    @Test fun concurrentUpdatesNeverChangeTheScope() {
        val gateway = create()
        val valid = joinTicket { put("can_publish", true) }
        val invalid = listOf("broken", joinTicket { put("scene", "1v1_voice") }, joinTicket { put("sub", "other") },
            joinTicket { put("room_id", "43") }, joinTicket { put("iss", "app10002") })
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0..99).map { i ->
                pool.submit {
                    assertFalse(gateway.updateBusinessToken(invalid[i % invalid.size]))
                    assertTrue(gateway.updateBusinessToken(valid))
                    assertEquals("42", gateway.businessRoomId)
                }
            }
            jobs.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
