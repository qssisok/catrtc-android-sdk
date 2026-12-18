// CatFrameCryptor.kt & CatOpusSdpRewriter.kt
// Android 端 AES-128-GCM 媒体帧加密 (PBKDF2-HMAC-SHA256 1000 次迭代) 与三大高音质档位 Opus SDP fmtp 改写器。

package com.keke.catrtc.crypto

import com.keke.catrtc.CatAudioProfile
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class CatFrameCryptor(passphrase: String, salt: String) {
    companion object {
        const val PBKDF2_ITERATIONS = 1000
        const val AES_128_KEY_BITS = 128
        const val GCM_NONCE_BYTES = 12
        const val GCM_TAG_BYTES = 16
    }

    private val secretKey: SecretKeySpec
    private val random = SecureRandom()

    init {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt.toByteArray(Charsets.UTF_8), PBKDF2_ITERATIONS, AES_128_KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val rawKey = factory.generateSecret(spec).encoded
        secretKey = SecretKeySpec(rawKey, "AES")
    }

    fun encryptOpusPayload(plainOpus: ByteArray, keyIndex: Byte = 0, unencryptedHeaderBytes: Int = 0): ByteArray {
        val headerLen = unencryptedHeaderBytes.coerceIn(0, plainOpus.size)
        val nonce = ByteArray(GCM_NONCE_BYTES).also { random.nextBytes(it) }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BYTES * 8, nonce))
        if (headerLen > 0) {
            cipher.updateAAD(plainOpus, 0, headerLen)
        }
        val cipherAndTag = cipher.doFinal(plainOpus, headerLen, plainOpus.size - headerLen)

        val out = ByteArray(headerLen + cipherAndTag.size + GCM_NONCE_BYTES + 2)
        if (headerLen > 0) {
            System.arraycopy(plainOpus, 0, out, 0, headerLen)
        }
        System.arraycopy(cipherAndTag, 0, out, headerLen, cipherAndTag.size)
        System.arraycopy(nonce, 0, out, headerLen + cipherAndTag.size, GCM_NONCE_BYTES)
        out[out.size - 2] = GCM_NONCE_BYTES.toByte()
        out[out.size - 1] = keyIndex
        return out
    }

    fun decryptOpusPayload(encryptedOpus: ByteArray): ByteArray {
        require(encryptedOpus.size >= GCM_TAG_BYTES + 4) { "Encrypted frame too short" }
        val ivLen = encryptedOpus[encryptedOpus.size - 2].toInt() and 0xFF
        require(ivLen in 1..16 && encryptedOpus.size >= ivLen + 2 + GCM_TAG_BYTES) { "Invalid IV length" }

        val ivStart = encryptedOpus.size - 2 - ivLen
        val nonce = encryptedOpus.copyOfRange(ivStart, ivStart + ivLen)

        for (unenc in intArrayOf(0, 1)) {
            if (ivStart < unenc + GCM_TAG_BYTES) continue
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BYTES * 8, nonce))
                if (unenc > 0) {
                    cipher.updateAAD(encryptedOpus, 0, unenc)
                }
                val plainBody = cipher.doFinal(encryptedOpus, unenc, ivStart - unenc)
                val out = ByteArray(unenc + plainBody.size)
                if (unenc > 0) {
                    System.arraycopy(encryptedOpus, 0, out, 0, unenc)
                }
                System.arraycopy(plainBody, 0, out, unenc, plainBody.size)
                return out
            } catch (_: Exception) {
                // try next unencrypted header length
            }
        }
        throw SecurityException("AES-128-GCM frame authentication failed")
    }
}

object CatOpusSdpRewriter {
    fun fmtpParameters(profile: CatAudioProfile): String = when (profile) {
        CatAudioProfile.VOICE_CHAT ->
            "minptime=10;useinbandfec=1;usedtx=1;stereo=0;sprop-stereo=0;maxaveragebitrate=48000"
        CatAudioProfile.MUSIC_STEREO ->
            "minptime=10;useinbandfec=1;usedtx=0;stereo=1;sprop-stereo=1;maxaveragebitrate=128000;cbr=0"
        CatAudioProfile.STUDIO_DIRECT ->
            "minptime=10;useinbandfec=1;usedtx=0;stereo=1;sprop-stereo=1;maxaveragebitrate=192000;cbr=1"
    }

    fun rewriteSdp(sdp: String, profile: CatAudioProfile): String {
        val sep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(sep).toMutableList()
        var opusPt: String? = null
        var rtpmapIdx = -1

        for ((idx, line) in lines.withIndex()) {
            if (line.startsWith("a=rtpmap:", ignoreCase = true) && line.contains("opus/48000", ignoreCase = true)) {
                val space = line.indexOf(' ')
                if (space > "a=rtpmap:".length) {
                    opusPt = line.substring("a=rtpmap:".length, space)
                    rtpmapIdx = idx
                    break
                }
            }
        }

        val pt = opusPt ?: return sdp
        val prefix = "a=fmtp:$pt "
        val target = "$prefix${fmtpParameters(profile)}"

        var replaced = false
        for (i in lines.indices) {
            if (lines[i].startsWith(prefix)) {
                lines[i] = target
                replaced = true
            }
        }
        if (!replaced && rtpmapIdx >= 0) {
            lines.add(rtpmapIdx + 1, target)
        }
        return lines.joinToString(sep)
    }
}
