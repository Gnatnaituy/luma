package app.luma.android.sync

import app.luma.android.core.json.JsonCodec
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 同步与传输共用的 AES-256-GCM `{nonce, ciphertext}` 信封（protocol §3）。
 *
 * 两端（Mac/Android）都用同一 wire 形态：nonce 12 字节随机、ciphertext 为
 * `ct||tag`、UTF-8 AAD 由调用方给出（同步固定 `/v1/sync`，传输为请求目标含查询串）。
 * 同步与传输复用同一份实现，避免两套 crypto 细节漂移。
 */
object AeadEnvelope {
    fun seal(plaintext: ByteArray, key: ByteArray, aad: String): String {
        val nonce = ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext)
        return buildJsonObject {
            put("nonce", Base64.getEncoder().encodeToString(nonce))
            put("ciphertext", Base64.getEncoder().encodeToString(ciphertext))
        }.toString()
    }

    /** 任何字段/解密失败都返回 null；调用方自行映射为 400 或协议错误。 */
    fun open(wire: String, key: ByteArray, aad: String): ByteArray? {
        val obj = runCatching { JsonCodec.json.parseToJsonElement(wire).jsonObject }.getOrNull() ?: return null
        val nonce = obj.str("nonce")
            ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size == NONCE_BYTES }
            ?: return null
        val ciphertext = obj.str("ciphertext")
            ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            null
        }
    }

    private fun kotlinx.serialization.json.JsonObject.str(name: String): String? =
        this[name]?.jsonPrimitive?.contentOrNull

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
}
