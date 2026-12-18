// Optional signaling probe for the preview. A WebSocket handshake does not establish a WebRTC media session.
package com.keke.catrtc.network

import com.keke.catrtc.CatAndroidSignalTransport
import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.crypto.CatFrameCryptor
import com.keke.catrtc.crypto.CatOpusSdpRewriter
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

class CatLiveKitWebSocketTransport(
    private val handshakeTimeoutMs: Long = 5_000L
) : CatAndroidSignalTransport {

    private val client = OkHttpClient.Builder()
        .connectTimeout(handshakeTimeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .build()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var currentProfile: CatAudioProfile = CatAudioProfile.MUSIC_STEREO
    @Volatile private var currentCryptor: CatFrameCryptor? = null
    @Volatile private var micEnabled: Boolean = false

    companion object {
        fun buildRtcUri(baseWsUrl: String, token: String): URI {
            val cleanBase = baseWsUrl.trim().trimEnd('/')
                .replaceFirst("^http://".toRegex(), "ws://")
                .replaceFirst("^https://".toRegex(), "wss://")
            val rtcPath = if (cleanBase.endsWith("/rtc")) cleanBase else "$cleanBase/rtc"
            val encToken = URLEncoder.encode(token, "UTF-8")
            return URI.create("$rtcPath?access_token=$encToken&auto_subscribe=1&sdk=android&version=${com.keke.catrtc.BuildConfig.SDK_VERSION}&protocol=15")
        }
    }

    override fun connect(wsUrl: String, token: String, profile: CatAudioProfile, cryptor: CatFrameCryptor?): Boolean {
        if (wsUrl.isBlank() || token.isBlank()) return false
        disconnect()
        val ready = CountDownLatch(1)
        val request = Request.Builder().url(buildRtcUri(wsUrl, token).toString()).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@CatLiveKitWebSocketTransport.webSocket = webSocket
                ready.countDown()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@CatLiveKitWebSocketTransport.webSocket === webSocket) {
                    this@CatLiveKitWebSocketTransport.webSocket = null
                }
                ready.countDown()
            }
        })
        val connected = try {
            ready.await(handshakeTimeoutMs, TimeUnit.MILLISECONDS) && webSocket === ws
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!connected) {
            ws.cancel()
            return false
        }
        currentProfile = profile
        currentCryptor = cryptor
        return true
    }

    override fun disconnect() {
        val ws = webSocket
        webSocket = null
        currentCryptor = null
        micEnabled = false
        ws?.close(1000, "leave")
    }

    override fun updateToken(token: String) {
        webSocket?.send(org.json.JSONObject().put("type", "refresh_token").put("token", token).toString())
    }

    override fun setMicPublishEnabled(enabled: Boolean) {
        micEnabled = enabled
        webSocket?.send(org.json.JSONObject().put("type", "mute_track").put("muted", !enabled).toString())
    }

    fun prepareLocalSdp(rawSdp: String): String {
        return CatOpusSdpRewriter.rewriteSdp(rawSdp, currentProfile)
    }

    fun sendOpusFrame(opusPayload: ByteArray) {
        if (!micEnabled) return
        val ws = webSocket ?: return
        val wire = currentCryptor?.encryptOpusPayload(opusPayload, keyIndex = 0, unencryptedHeaderBytes = 1) ?: opusPayload
        ws.send(wire.toByteString())
    }
}
