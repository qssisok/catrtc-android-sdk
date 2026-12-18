// CatGatewayClient.kt & CatTokenExpiryScheduler.kt
// 对接 catrtc-gateway 的 POST /v2/rtc/token、POST /v2/rtc/fallback 与 JWT 提前 120s 续期监控器 (kb/03)。

package com.keke.catrtc.network

import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.CatDevice3APolicy
import com.keke.catrtc.CatRtcSessionConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class CatFallbackResult(
    val triggered: Boolean,
    val provider: String,
    val reason: String,
    val newSession: CatRtcSessionConfig?
)

class CatGatewayClient(private val baseUrl: String) {

    fun fetchTokenSession(
        uid: String,
        roomId: String,
        scene: String = "party_voice",
        deviceModel: String = "Android",
        osVersion: String = "14",
        preferSoundCard: Boolean = false,
        isHost: Boolean = false
    ): CatRtcSessionConfig {
        val body = JSONObject().apply {
            put("room_id", roomId)
            put("scene", scene)
            put("platform", "android")
            put("sdk_version", "1.0.0")
            put("device_model", deviceModel)
            put("os_version", osVersion)
            put("prefer_sound_card", preferSoundCard)
        }
        val headers = mutableMapOf("X-Keke-UID" to uid)
        if (isHost) headers["X-Keke-Is-Host"] = "true"

        val respJson = postJson("${baseUrl.trimEnd('/')}/v2/rtc/token", body.toString(), headers)
        val root = JSONObject(respJson)
        check(root.optInt("code", -1) == 0) { "fetchTokenSession failed: ${root.optString("message")}" }
        return parseSessionData(root.getJSONObject("data"))
    }

    fun reportFallback(
        uid: String,
        roomId: String,
        errorCode: Int,
        detail: String,
        rttMs: Int = -1,
        isHost: Boolean = false
    ): CatFallbackResult {
        val body = JSONObject().apply {
            put("room_id", roomId)
            put("error_code", errorCode)
            put("detail", detail)
            put("rtt_ms", rttMs)
        }
        val headers = mutableMapOf("X-Keke-UID" to uid)
        if (isHost) headers["X-Keke-Is-Host"] = "true"

        val respJson = postJson("${baseUrl.trimEnd('/')}/v2/rtc/fallback", body.toString(), headers)
        val root = JSONObject(respJson)
        val data = root.optJSONObject("data") ?: return CatFallbackResult(false, "catrtc", "empty_data", null)
        val sessionObj = data.optJSONObject("session")
        return CatFallbackResult(
            triggered = data.optBoolean("fallback_triggered", false),
            provider = data.optString("provider", "catrtc"),
            reason = data.optString("reason", ""),
            newSession = sessionObj?.let { parseSessionData(it) }
        )
    }

    fun reportTelemetry(
        uid: String,
        roomId: String,
        event: String = "stats",
        role: String = "audience",
        muted: Boolean = true,
        audioLevel: Int = 0,
        bgmPlaying: Boolean = false,
        rttMs: Int = 20,
        jitterMs: Int = 2,
        txLossPct: Double = 0.0,
        rxLossPct: Double = 0.0,
        txBitrateKbps: Double = 0.0,
        rxBitrateKbps: Double = 128.0,
        audioRoute: String = "speaker",
        aecEnabled: Boolean = true,
        audioProfile: String = "music_stereo",
        deviceModel: String = "Android",
        osVersion: String = "14",
        networkType: String = "wifi"
    ) {
        val body = JSONObject().apply {
            put("room_id", roomId)
            put("uid", uid)
            put("event", event)
            put("role", role)
            put("muted", muted)
            put("audio_level", audioLevel)
            put("bgm_playing", bgmPlaying)
            put("rtt_ms", rttMs)
            put("jitter_ms", jitterMs)
            put("tx_loss_pct", txLossPct)
            put("rx_loss_pct", rxLossPct)
            put("tx_bitrate_kbps", txBitrateKbps)
            put("rx_bitrate_kbps", rxBitrateKbps)
            put("audio_route", audioRoute)
            put("aec_enabled", aecEnabled)
            put("audio_profile", audioProfile)
            put("platform", "android")
            put("device_model", deviceModel)
            put("os_version", osVersion)
            put("network_type", networkType)
        }
        runCatching {
            postJson("${baseUrl.trimEnd('/')}/v2/rtc/telemetry", body.toString(), mapOf("X-Keke-UID" to uid))
        }
    }

    private fun parseSessionData(d: JSONObject): CatRtcSessionConfig {
        val catCfg = d.optJSONObject("catrtc_config")
        val agoraCfg = d.optJSONObject("agora_config")
        val enc = d.optJSONObject("encryption")
        val policy = d.optJSONObject("device_3a_policy")

        val profileWire = catCfg?.optString("audio_profile", "music_stereo") ?: "music_stereo"
        val profile = CatAudioProfile.entries.firstOrNull { it.wireValue == profileWire } ?: CatAudioProfile.MUSIC_STEREO
        val encEnabled = enc?.optBoolean("enabled", false) == true

        return CatRtcSessionConfig(
            provider = d.optString("provider", "catrtc"),
            roomId = d.optString("room_id"),
            uid = d.optString("uid"),
            token = d.optString("token"),
            wsUrl = catCfg?.optString("ws_url")?.takeIf { it.isNotEmpty() },
            backupWsUrl = catCfg?.optString("backup_ws_url")?.takeIf { it.isNotEmpty() },
            agoraAppId = agoraCfg?.optString("app_id")?.takeIf { it.isNotEmpty() },
            audioProfile = profile,
            encryptionKey = if (encEnabled) enc?.optString("key") else null,
            encryptionSalt = if (encEnabled) enc?.optString("salt", "keke_rtc_salt_v1") else null,
            device3APolicy = CatDevice3APolicy(
                aecMode = policy?.optString("aec_mode", "auto") ?: "auto",
                aiNsLevel = policy?.optInt("ai_ns_level", 1) ?: 1,
                captureLatencyOffsetMs = policy?.optInt("capture_latency_offset_ms", 0) ?: 0
            )
        )
    }

    private fun postJson(endpoint: String, jsonBody: String, headers: Map<String, String>): String {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 4_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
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
