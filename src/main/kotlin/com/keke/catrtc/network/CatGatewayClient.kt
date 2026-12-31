// CatGatewayClient.kt & CatTokenExpiryScheduler.kt
// 对接 catrtc-gateway 的 POST /v2/rtc/token、POST /v2/rtc/fallback 与 JWT 提前 120s 续期监控器 (kb/03)。

package com.keke.catrtc.network

import com.keke.catrtc.CallProgress
import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.CatDevice3APolicy
import com.keke.catrtc.CatRtcSessionConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class CatFallbackResult(
    val triggered: Boolean,
    val provider: String,
    val reason: String,
    val newSession: CatRtcSessionConfig?,
    val routeVersion: Long = 0L
)

data class CatRoomRoute(val roomId: String, val provider: String, val routeVersion: Long)

class CatGatewayClient private constructor(
    private val baseUrl: String,
    private val businessToken: (() -> String)?,
    val appId: String?,
    val userId: String?,
    private val development: Boolean,
    private val appProvider: ((String, String) -> String)?,
    initialTicket: BusinessTicket? = null
) {
    companion object {
        /** Bind a server-issued catrtc-join JWT to a gateway origin. No AppSecret belongs here. */
        @JvmStatic @JvmOverloads
        fun fromBusinessToken(
            baseUrl: String,
            appId: String,
            businessToken: String,
            allowInsecureDevelopment: Boolean = false
        ): CatGatewayClient {
            val url = try { java.net.URI(baseUrl) } catch (_: Exception) { null }
            require(url != null && url.host != null && url.rawUserInfo == null &&
                url.rawQuery == null && url.rawFragment == null && url.rawPath in listOf("", "/") &&
                (url.port == -1 || url.port in 1..65535) && !url.rawAuthority.endsWith(':') &&
                (url.scheme == "https" || allowInsecureDevelopment && url.scheme == "http")) {
                "Expected an HTTPS gateway origin"
            }
            require(appId.matches(Regex("[A-Za-z0-9]{8,32}"))) { "Invalid application" }
            val ticket = requireNotNull(BusinessTicket.read(appId, businessToken)) { "Invalid business ticket" }
            return CatGatewayClient(baseUrl, null, appId, ticket.uid, allowInsecureDevelopment, null, ticket)
        }
    }

    // A single immutable snapshot per operation. Updates can only replace the same scope.
    @Volatile private var boundTicket = initialTicket

    /** Null for the original provider and development constructors. */
    val businessRoomId: String? get() = boundTicket?.room

    /** Replace the ticket for subsequent requests. Call renewToken to update active media. */
    fun updateBusinessToken(businessToken: String): Boolean {
        val current = boundTicket ?: return false
        val next = BusinessTicket.read(checkNotNull(appId), businessToken) ?: return false
        if (next.uid != current.uid || next.room != current.room || next.scene != current.scene) return false
        boundTicket = next
        return true
    }

    @JvmOverloads constructor(baseUrl: String, businessToken: (() -> String)? = null) :
        this(baseUrl, businessToken, null, null, false, null)

    /** The host supplies a short-lived server-issued ticket for this user and room.
     * The provider runs on the caller's network thread, including during recovery. */
    @JvmOverloads constructor(
        baseUrl: String, appId: String, uid: String, allowInsecureDevelopment: Boolean = false,
        tokenProvider: (uid: String, roomId: String) -> String
    ) : this(baseUrl, null, appId, uid, allowInsecureDevelopment, tokenProvider) {
        val url = java.net.URI(baseUrl)
        require(appId.matches(Regex("[A-Za-z0-9]{8,32}")) && uid.isNotBlank() &&
            uid.trim() == uid && uid.none(Char::isISOControl)) { "Invalid application or user" }
        require(url.host != null && url.userInfo == null && url.rawQuery == null && url.rawFragment == null &&
            (url.scheme == "https" || allowInsecureDevelopment && url.scheme == "http")) {
            "Expected an HTTPS gateway"
        }
    }

    internal fun owns(session: CatRtcSessionConfig) =
        appId == session.appId && (appId == null || (userId == session.uid && !session.mediaRoomId.isNullOrBlank() &&
            (businessRoomId == null || businessRoomId == session.roomId)))

    private fun checkApplication(data: JSONObject) {
        check(if (appId == null) data.isNull("app_id") else data.opt("app_id") == appId) {
            "Mismatched application"
        }
    }

    /** Exchange a fresh business ticket on a worker thread. */
    fun fetchTokenSession(roomId: String): CatRtcSessionConfig =
        fetchTokenSession(checkNotNull(userId) { "Bind an app and user first" }, roomId)


    /** Host-provided brand with user authorization. Set null to stop reporting. Never read from SIM or IP. */
    @Volatile var telemetryCarrier: String? = null
        set(value) {
            val brand = value?.trim()?.takeIf(String::isNotEmpty)
            require(brand == null || (brand.toByteArray(Charsets.UTF_8).size <= 48 &&
                brand.none(Char::isISOControl))) { "Invalid carrier brand" }
            field = brand
        }

    private fun businessHeaders(uid: String, roomId: String, isHost: Boolean = false, seat: Boolean? = null): Map<String, String> {
        val bound = boundTicket
        if (bound != null || appProvider != null) {
            require(uid == userId && roomId.isNotBlank() && !isHost && seat == null) {
                "Invalid application user, room or seat hint"
            }
            val ticket = bound?.value(uid, roomId) ?: checkNotNull(appProvider).invoke(uid, roomId)
            require(ticket.isNotEmpty() && ticket.all { it in '!'..'~' }) { "Invalid room ticket" }
            return mapOf("X-Keke-UID" to uid, "Authorization" to "Bearer $ticket")
        }
        if (businessToken != null) {
            require(seat == null && !isHost) { "Development hints are disabled for business sessions" }
            val token = businessToken.invoke()
            require(token.isNotBlank() && token.none { it.isWhitespace() }) { "Invalid business token" }
            return mapOf("Authorization" to "Bearer $token")
        }
        return buildMap {
            put("X-Keke-UID", uid)
            if (isHost) put("X-Keke-Is-Host", "true")
            seat?.let { put("X-Keke-On-Mic", it.toString()) }
        }
    }

    /** Query the authoritative route after a switch notification or app resume. */
    fun fetchRoute(uid: String, roomId: String): CatRoomRoute {
        require(uid.isNotBlank() && roomId.isNotBlank())
        val room = URLEncoder.encode(roomId, "UTF-8")
        val root = parseReply(request("${baseUrl.trimEnd('/')}/v2/rtc/route?room_id=$room", null, businessHeaders(uid, roomId)))
        check(root.optInt("code", -1) == 0) { "Route unavailable" }
        val data = root.getJSONObject("data")
        checkApplication(data)
        return CatRoomRoute(data.getString("room_id"), data.getString("provider"), data.getLong("route_version")).also {
            check(it.roomId == roomId && it.provider in setOf("catrtc", "agora") && it.routeVersion >= 0)
        }
    }

    fun fetchTokenSession(
        uid: String,
        roomId: String,
        scene: String = boundTicket?.scene ?: "party_voice",
        deviceModel: String = android.os.Build.MODEL.orEmpty(),
        osVersion: String = android.os.Build.VERSION.RELEASE.orEmpty(),
        preferSoundCard: Boolean = false,
        isHost: Boolean = false,
        // Honored only by an isolated development gateway. Production seats are server-side.
        developmentSeat: Boolean? = null,
        preferredRegion: String? = null
    ): CatRtcSessionConfig {
        boundTicket?.let { require(scene == it.scene) { "Mismatched business ticket scene" } }
        val body = JSONObject().apply {
            put("room_id", roomId)
            put("scene", scene)
            put("platform", "android")
            put("sdk_version", com.keke.catrtc.BuildConfig.SDK_VERSION)
            put("device_model", deviceModel)
            put("os_version", osVersion)
            put("prefer_sound_card", preferSoundCard)
            preferredRegion?.trim()?.takeIf(String::isNotEmpty)?.let { put("preferred_region", it) }
        }
        val headers = businessHeaders(uid, roomId, isHost, developmentSeat)
        val respJson = request("${baseUrl.trimEnd('/')}/v2/rtc/token", body.toString(), headers)
        val root = parseReply(respJson)
        check(root.optInt("code", -1) == 0) { "fetchTokenSession failed (${root.optInt("code", -1)})" }
        return parseSessionData(root.getJSONObject("data")).also {
            check(it.uid == uid && it.roomId == roomId && it.token.isNotBlank()) { "Mismatched session" }
        }
    }

    fun reportFallback(
        uid: String,
        roomId: String,
        errorCode: Int,
        detail: String,
        rttMs: Int = -1,
        isHost: Boolean = false,
        routeVersion: Long = 0L
    ): CatFallbackResult {
        val body = JSONObject().apply {
            put("room_id", roomId)
            put("error_code", errorCode)
            put("detail", detail)
            put("rtt_ms", rttMs)
            put("route_version", routeVersion)
        }
        val headers = businessHeaders(uid, roomId, isHost)

        val respJson = request("${baseUrl.trimEnd('/')}/v2/rtc/fallback", body.toString(), headers)
        val root = parseReply(respJson)
        check(root.optInt("code", -1) == 0) { "Fallback evaluation failed" }
        val data = root.getJSONObject("data")
        checkApplication(data)
        val sessionObj = data.optJSONObject("session")
        return CatFallbackResult(
            triggered = data.optBoolean("fallback_triggered", false),
            provider = data.optString("provider", "catrtc"),
            reason = data.optString("reason", ""),
            newSession = sessionObj?.let { parseSessionData(it) }?.also {
                check(it.uid == uid && it.roomId == roomId && it.provider == data.getString("provider"))
            },
            routeVersion = data.optLong("route_version", 0)
        )
    }

    internal fun reportTelemetry(
        session: CatRtcSessionConfig, event: String, sample: com.keke.catrtc.CatMediaSample?,
        progress: CallProgress? = sample?.callProgress,
        delivery: TelemetryOutbox.Delivery? = null
    ): Boolean {
        check(owns(session)) { "Mismatched telemetry application" }
        val body = sample?.toJson() ?: JSONObject()
        if (sample == null) progress?.write(body)
        delivery?.let {
            body.put("sampled_at_ms", it.sampledAtMs).put("upload_attempt", it.attempt)
                .put("replayed", it.replayed)
        }
        body.put("room_id", session.roomId).put("uid", session.uid).put("event", event)
            .put("platform", "android").put("device_model", android.os.Build.MODEL)
            .put("os_version", android.os.Build.VERSION.RELEASE)
            .put("audio_profile", session.audioProfile.wireValue)
        val headers = mapOf("X-Keke-UID" to session.uid, "Authorization" to "Bearer " + session.token)
        val response = request(baseUrl.trimEnd('/') + "/v2/rtc/telemetry", body.toString(), headers, telemetry = true)
        val reply = parseReply(response)
        check(reply.optInt("code", -1) == 0) { "Telemetry rejected" }
        return reply.optJSONObject("data")?.opt("rejoin_required") == true
    }

    private fun parseReply(body: String): JSONObject = try {
        JSONObject(body)
    } catch (_: org.json.JSONException) {
        // A gateway or proxy may echo the submitted credential in an invalid response.
        throw IllegalStateException("Invalid gateway response")
    }

    private fun parseSessionData(d: JSONObject): CatRtcSessionConfig {
        checkApplication(d)
        val catCfg = d.optJSONObject("catrtc_config")
        val agoraCfg = d.optJSONObject("agora_config")
        val enc = d.optJSONObject("encryption")
        val policy = d.optJSONObject("device_3a_policy")

        val profileWire = catCfg?.optString("audio_profile", "music_stereo") ?: "music_stereo"
        val profile = CatAudioProfile.entries.firstOrNull { it.wireValue == profileWire } ?: CatAudioProfile.MUSIC_STEREO
        val encEnabled = enc?.optBoolean("enabled", false) == true

        return CatRtcSessionConfig(
            appId = appId,
            mediaRoomId = if (appId != null) d.getString("media_room_id") else null,
            provider = d.getString("provider").also { require(it == "catrtc" || it == "agora") },
            routeVersion = d.optLong("route_version", 0L).also { require(it >= 0) },
            roomId = d.optString("room_id"),
            uid = d.optString("uid"),
            token = d.optString("token"),
            wsUrl = catCfg?.optString("ws_url")?.takeIf { it.isNotEmpty() },
            backupWsUrl = catCfg?.optString("backup_ws_url")?.takeIf { it.isNotEmpty() },
            agoraAppId = agoraCfg?.optString("app_id")?.takeIf { it.isNotEmpty() },
            audioProfile = profile,
            stereoSupported = catCfg?.opt("stereo_supported") == true,
            region = (catCfg?.opt("region") as? String)?.takeIf(String::isNotBlank),
            nodeId = (catCfg?.opt("node_id") as? String)?.takeIf(String::isNotBlank),
            encryptionKey = if (encEnabled) enc!!.getString("key").also { require(it.isNotBlank()) } else null,
            encryptionSalt = if (encEnabled) enc!!.getString("salt").also { require(it.isNotBlank()) } else null,
            device3APolicy = CatDevice3APolicy(
                aecMode = policy?.optString("aec_mode", "auto") ?: "auto",
                aiNsLevel = policy?.optInt("ai_ns_level", 1) ?: 1,
                captureLatencyOffsetMs = policy?.optInt("capture_latency_offset_ms", 0) ?: 0
            )
        ).also { cfg ->
            if (appId != null) {
                check(owns(cfg) && cfg.provider == "catrtc" && cfg.validMediaToken(cfg.token)) {
                    "Invalid CatRTC application grant"
                }
                check(!cfg.wsUrl.isNullOrBlank())
                for (endpoint in listOfNotNull(cfg.wsUrl, cfg.backupWsUrl)) {
                    val url = java.net.URI(endpoint)
                    check(url.host != null && url.userInfo == null &&
                        (url.scheme == "wss" || development && url.scheme == "ws")) {
                        "Invalid media endpoint"
                    }
                }
            }
        }
    }

    private fun request(endpoint: String, jsonBody: String?, headers: Map<String, String>, telemetry: Boolean = false): String {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            if (appId != null) setRequestProperty("X-CatRTC-App-ID", appId)
            requestMethod = if (jsonBody == null) "GET" else "POST"
            connectTimeout = if (telemetry) 1_500 else 4_000
            readTimeout = if (telemetry) 2_000 else 4_000
            doOutput = jsonBody != null
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            if (jsonBody != null) conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (telemetry && conn.responseCode !in 200..299) throw TelemetryOutbox.HttpFailure(conn.responseCode)
            check(conn.responseCode in 200..299) { "Gateway HTTP ${conn.responseCode}" }
            val stream = conn.inputStream
            stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}

// Decode only for local identity checks. The gateway and media server verify signatures.
internal fun CatRtcSessionConfig.validMediaToken(jwt: String): Boolean {
    if (appId == null) return mediaRoomId == null && jwt.isNotBlank()
    return try {
        val parts = jwt.split('.')
        if (parts.size != 3 || parts.any { it.isEmpty() }) return false
        val claims = JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
        val video = claims.getJSONObject("video")
        claims.opt("app_id") == appId && claims.opt("room_id") == roomId && claims.opt("sub") == uid &&
            !mediaRoomId.isNullOrBlank() && video.opt("room") == mediaRoomId && video.opt("roomJoin") == true &&
            claims.getLong("exp") > System.currentTimeMillis() / 1000
    } catch (_: Exception) {
        false
    }
}

class CatTokenExpiryScheduler {
    companion object {
        const val PRE_EXPIRY_LEAD_SECONDS = 120L

        fun parseJwtExpirationUnix(jwt: String): Long? {
            val parts = jwt.split('.')
            if (parts.size != 3) return null
            return try {
                val decoded = Base64.getUrlDecoder().decode(parts[1])
                val payloadStr = String(decoded, Charsets.UTF_8)
                val expIdx = payloadStr.indexOf("\"exp\"")
                if (expIdx < 0) return null
                val colon = payloadStr.indexOf(':', expIdx)
                if (colon < 0) return null
                val digits = payloadStr.substring(colon + 1).trimStart()
                    .takeWhile { it.isDigit() }
                digits.toLongOrNull()
            } catch (_: Throwable) {
                null
            }
        }
    }

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CatRTC-TokenExpiry").apply { isDaemon = true }
    }
    private var scheduledTask: ScheduledFuture<*>? = null

    fun schedule(jwt: String, nowUnixSec: Long = System.currentTimeMillis() / 1000L, onWillExpire: () -> Unit) {
        cancel()
        val expSec = parseJwtExpirationUnix(jwt) ?: return
        val delayMs = (((expSec - PRE_EXPIRY_LEAD_SECONDS) - nowUnixSec) * 1000L).coerceAtLeast(10L)
        scheduledTask = executor.schedule({
            onWillExpire()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    fun cancel() {
        scheduledTask?.cancel(false)
        scheduledTask = null
    }

    fun shutdown() {
        cancel()
        executor.shutdownNow()
    }
}
