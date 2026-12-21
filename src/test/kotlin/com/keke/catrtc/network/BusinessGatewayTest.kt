package com.keke.catrtc.network

import java.net.ServerSocket
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class BusinessGatewayTest {
    @Test fun fetchesFreshTicketForEachOperationAndUsesOnlySessionBearerForTelemetry() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val headers = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<JSONObject>()
        val worker = thread(isDaemon = true) {
            repeat(4) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val (method, target) = reader.readLine().split(" ")
                    val operation = target.substringBefore('?').substringAfterLast('/')
                    val fields = generateSequence { reader.readLine() }.takeWhile { it.isNotBlank() }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val length = fields["content-length"]?.toInt() ?: 0
                    val body = CharArray(length) { reader.read().toChar() }
                    val auth = fields["authorization"]
                    val id = fields["x-keke-uid"]
                    headers.add("$operation $method $auth $id")
                    if (method == "POST") reports.add(JSONObject(String(body)))
                    val data = JSONObject().put("room_id", "42").put("uid", "me").put("provider", "catrtc")
                        .put("route_version", 5000000000L).put("token", "rtc")
                    if (operation == "token") data.put("catrtc_config",JSONObject()
                        .put("region","west").put("node_id","node-a"))
                    if (operation == "telemetry") data.put("rejoin_required",true)
                    val bytes = JSONObject().put("code", 0).put("data", data).toString().toByteArray()
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(response.toByteArray() + bytes)
                }
            }
        }
        try {
            var number = 0
            val client = CatGatewayClient("http://127.0.0.1:${server.localPort}") { "biz${++number}" }
            val cfg = client.fetchTokenSession("me", "42", deviceModel = "model", osVersion = "35", preferredRegion = " west ")
            assertEquals(5000000000L, cfg.routeVersion)
            assertFalse(cfg.stereoSupported)
            assertEquals("west",cfg.region)
            assertEquals("node-a",cfg.nodeId)
            assertEquals("west",reports.first().getString("preferred_region"))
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
            assertEquals(listOf("token POST Bearer biz1 null", "route GET Bearer biz2 null",
                "fallback POST Bearer biz3 null", "telemetry POST Bearer rtc me"), headers)
            assertThrows(IllegalArgumentException::class.java) {
                client.fetchTokenSession("me", "42", deviceModel = "model", osVersion = "35", developmentSeat = true)
            }
            assertEquals(3, number)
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
