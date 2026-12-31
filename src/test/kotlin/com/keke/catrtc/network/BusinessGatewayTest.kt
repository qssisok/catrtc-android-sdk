package com.keke.catrtc.network

import java.net.ServerSocket
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class BusinessGatewayTest {
    @Test fun fetchesFreshTicketForEachOperationAndUsesOnlySessionBearerForTelemetry() = exercise(false)

    @Test fun applicationIdentitySurvivesExchangeRouteFallbackAndTelemetry() = exercise(true)

    @Test fun refusesInvalidApplicationAndUnencryptedGateway() {
        assertThrows(IllegalArgumentException::class.java) {
            CatGatewayClient("http://gateway.example", "app10001", "me") { _, _ -> "a" }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CatGatewayClient("https://gateway.example", "invalid!", "me") { _, _ -> "a" }
        }
        val client = CatGatewayClient("https://gateway.example", "app10001", "me") { _, _ -> error("Unexpected exchange") }
        assertThrows(IllegalArgumentException::class.java) { client.fetchRoute("other", "42") }
    }

    @Test fun boundTicketSendsItsSceneAndUsesTheUpdatedCredentialForRecovery() = exercise(true, true)

    private fun exercise(application: Boolean, bound: Boolean = false) {
        val app = "app10001"
        val physical = "app10001:42"
        val claims = JSONObject().put("app_id", app).put("room_id", "42").put("sub", "me")
            .put("video", JSONObject().put("room", physical).put("roomJoin", true))
            .put("exp", System.currentTimeMillis() / 1000 + 3600)
        val jwt = "e30." + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(claims.toString().toByteArray()) + ".test"
        val apps = CopyOnWriteArrayList<String?>()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val headers = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<JSONObject>()
        val worker = thread(isDaemon = true) {
            repeat(if (bound) 5 else 4) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val (method, target) = reader.readLine().split(" ")
                    val operation = target.substringBefore('?').substringAfterLast('/')
                    val fields = generateSequence { reader.readLine() }.takeWhile { it.isNotBlank() }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val length = fields["content-length"]?.toInt() ?: 0
                    val body = CharArray(length) { reader.read().toChar() }
                    apps.add(fields["x-catrtc-app-id"])
                    val auth = fields["authorization"]
                    val id = fields["x-keke-uid"]
                    headers.add("$operation $method $auth $id")
                    if (method == "POST") reports.add(JSONObject(String(body)))
                    val data = JSONObject().put("room_id", "42").put("uid", "me").put("provider", "catrtc")
                        .put("route_version", 5000000000L).put("token", "rtc")
                    if (application) data.put("app_id", app).put("media_room_id", physical).put("token", jwt)
                    if (operation == "token") data.put("catrtc_config",JSONObject()
                        .put("ws_url","wss://media.example").put("region","west").put("node_id","node-a"))
                    if (operation == "telemetry") data.put("rejoin_required",true)
                    val bytes = JSONObject().put("code", 0).put("data", data).toString().toByteArray()
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(response.toByteArray() + bytes)
                }
            }
        }
        try {
            var number = 0
            val base = "http://127.0.0.1:" + server.localPort
            val first = joinTicket { put("scene", "1v1_voice") }
            val renewed = joinTicket { put("scene", "1v1_voice").put("can_publish", true) }
            val client = if (bound) CatGatewayClient.fromBusinessToken("$base/", app, first, true)
            else if (!application) CatGatewayClient(base) { "biz" + (++number) }
            else CatGatewayClient(base, app, "me", allowInsecureDevelopment = true) { user, room ->
                assertEquals("me", user)
                assertEquals("42", room)
                "biz" + (++number)
            }
            val cfg = client.fetchTokenSession("me", "42", deviceModel = "model", osVersion = "35", preferredRegion = " west ")
            assertEquals(5000000000L, cfg.routeVersion)
            assertFalse(cfg.stereoSupported)
            assertEquals("west",cfg.region)
            assertEquals("node-a",cfg.nodeId)
            assertEquals("west",reports.first().getString("preferred_region"))
            if (bound) {
                assertEquals("1v1_voice", reports.first().getString("scene"))
                assertTrue(client.updateBusinessToken(renewed))
                assertFalse(client.updateBusinessToken(joinTicket()))
                assertThrows(IllegalStateException::class.java) {
                    client.reportTelemetry(cfg.copy(roomId = "another"), "leave", null)
                }
            }
            assertEquals(cfg.routeVersion, client.fetchRoute("me", "42").routeVersion)
            client.reportFallback("me", "42", 2001, "test", routeVersion = cfg.routeVersion)
            val call = com.keke.catrtc.CallQuality { 55L }
            call.joined()
            assertTrue(client.reportTelemetry(cfg, "stats", null, call.next()))
            assertEquals(5000000000L, reports[1].getLong("route_version"))
            assertEquals(call.id, reports.last().getString("call_id"))
            assertEquals(1L, reports.last().getLong("sample_seq"))
            for (key in listOf("region", "node_id","route_version","preferred_region"))
                assertFalse(reports.last().has(key))
            val expected = if (application) "me" else "null"
            if (bound) {
                assertEquals(cfg.routeVersion, client.fetchTokenSession("42").routeVersion)
                assertEquals("1v1_voice", reports.last().getString("scene"))
                assertTrue(headers == listOf("token POST Bearer $first me", "route GET Bearer $renewed me",
                    "fallback POST Bearer $renewed me", "telemetry POST Bearer " + cfg.token + " me",
                    "token POST Bearer $renewed me"))
            } else assertEquals(listOf("token POST Bearer biz1 $expected", "route GET Bearer biz2 $expected",
                "fallback POST Bearer biz3 $expected", "telemetry POST Bearer " + cfg.token + " me"), headers)
            assertEquals(List(if (bound) 5 else 4) { if (application) app else null }, apps)
            if (application) {
                assertEquals(physical, cfg.signalRoom)
                assertEquals("42", reports.last().getString("room_id"))
                assertFalse(cfg.copy(appId = "app10002").validMediaToken(jwt))
                assertFalse(cfg.copy(mediaRoomId = "42").validMediaToken(jwt))
                assertFalse(cfg.copy(uid = "another").validMediaToken(jwt))
                assertFalse(RoomRecovery.matches(cfg, cfg.copy(appId = "app10002")))
                assertThrows(IllegalStateException::class.java) {
                    client.reportTelemetry(cfg.copy(appId = "app10002"), "leave", null)
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                client.fetchTokenSession("me", "42", deviceModel = "model", osVersion = "35", developmentSeat = true)
            }
            assertEquals(if (bound) 0 else 3, number)
        } finally {
            server.close()
            worker.join(1000)
        }
    }

    @Test fun refusesBlankBusinessTokenRatherThanFallingBackToDevHeaders() {
        val client = CatGatewayClient("https://gateway.example") { "" }
        assertThrows(IllegalArgumentException::class.java) { client.fetchRoute("me", "42") }
    }

    @Test fun carrierOnlyFromHostWithUtf8ByteLimitAndExplicitRemoval() {
        val client = CatGatewayClient("https://gateway.example")
        assertNull(client.telemetryCarrier)
        val brand = "甲".repeat(16)
        client.telemetryCarrier = " $brand "
        assertEquals(brand,client.telemetryCarrier)
        assertThrows(IllegalArgumentException::class.java) { client.telemetryCarrier = brand + "x" }
        assertThrows(IllegalArgumentException::class.java) { client.telemetryCarrier = "a\nb" }
        val call = com.keke.catrtc.CallQuality { 45L }
        val body = JSONObject()
        call.next(client.telemetryCarrier).write(body)
        assertEquals(brand,body.getString("carrier"))
        client.telemetryCarrier = null
        call.next(client.telemetryCarrier).write(body)
        assertFalse(body.has("carrier"))
    }
}
