package app.luma.android.sync

import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 配对纯函数（契约 §3.8 / 协议 §2–§3）。密钥经屏幕光学通道传递，不经网络。
 *
 * - [parse]：`luma://pair?v=1&host=&port=&key=<base64url 32字节>&mac=<mac端deviceId>`，
 *   任何字段缺失/非法都返回 null；
 * - [proof]：HMAC-SHA256(key, deviceId + "\\n" + deviceName + "\\n" + platform)，
 *   向 Mac 证明 Android 持有二维码中的 key，key 本身不出现在网络上；
 * - [deriveAeadKey]：HKDF-SHA256，salt = "luma-sync-v1" + macDeviceId + androidDeviceId，
 *   info = "luma-aead-v1"，L = 32（协议 §3）。
 */
object Pairing {

    /** 配对二维码邀请。key 为 32 字节随机密钥（base64url 编码在 URI 中）。 */
    data class Invite(
        val host: String,
        val port: Int,
        val key: ByteArray,
        val macDeviceId: String,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Invite &&
                host == other.host &&
                port == other.port &&
                key.contentEquals(other.key) &&
                macDeviceId == other.macDeviceId

        override fun hashCode(): Int {
            var result = host.hashCode()
            result = 31 * result + port
            result = 31 * result + key.contentHashCode()
            result = 31 * result + macDeviceId.hashCode()
            return result
        }
    }

    /** 解析配对 URI；scheme/version/host/port/key 长度任一不合法即 null。 */
    fun parse(uri: String): Invite? {
        val parsed = runCatching { URI(uri.trim()) }.getOrNull() ?: return null
        if (!parsed.scheme.equals(SCHEME, ignoreCase = true)) return null
        if (parsed.authority != PAIR_AUTHORITY) return null
        val query = parsed.rawQuery ?: return null
        val params = LinkedHashMap<String, String>()
        for (part in query.split('&')) {
            val index = part.indexOf('=')
            if (index <= 0) continue
            params[percentDecode(part.substring(0, index))] = percentDecode(part.substring(index + 1))
        }
        if (params["v"] != VERSION.toString()) return null

        val host = params["host"]?.takeIf { it.isNotEmpty() } ?: return null
        if (!isLocalHost(host)) return null
        val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val key = params["key"]
            ?.let { decodeBase64Url(it) }
            ?.takeIf { it.size == KEY_LENGTH_BYTES }
            ?: return null
        val macDeviceId = params["mac"]?.takeIf { it.isNotEmpty() } ?: return null
        return Invite(host, port, key, macDeviceId)
    }

    /** proof = HMAC-SHA256(key, deviceId + "\n" + deviceName + "\n" + platform)。 */
    fun proof(key: ByteArray, deviceId: String, deviceName: String, platform: String): ByteArray =
        hmacSha256(key, (deviceId + "\n" + deviceName + "\n" + platform).toByteArray(Charsets.UTF_8))

    /**
     * 只接受回环、RFC1918、链路本地、CGNAT 与 IPv6 ULA/链路本地地址。
     * 明文 HTTP 只应发往局域网；公网地址（含伪造二维码）一律拒绝。
     */
    internal fun isLocalHost(host: String): Boolean {
        var value = host.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (value.isEmpty()) return false
        if (value.startsWith("::ffff:") && value.count { it == '.' } == 3) {
            value = value.removePrefix("::ffff:")
        }
        if (value.contains(':')) {
            return value == "::1" ||
                value.startsWith("fe80:") ||
                value.startsWith("fc") ||
                value.startsWith("fd")
        }
        val parts = value.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return when {
            parts[0] == 10 || parts[0] == 127 -> true
            parts[0] == 172 && parts[1] in 16..31 -> true
            parts[0] == 192 && parts[1] == 168 -> true
            parts[0] == 169 && parts[1] == 254 -> true
            parts[0] == 100 && parts[1] in 64..127 -> true
            else -> false
        }
    }

    /**
     * AEAD = HKDF-SHA256(ikm=配对key,
     *   salt="luma-sync-v1"+macDeviceId+androidDeviceId, info="luma-aead-v1", L=32)。
     * 两端设备 id 均已知，可各自独立派生（协议 §3）。
     */
    fun deriveAeadKey(pairingKey: ByteArray, macDeviceId: String, androidDeviceId: String): ByteArray =
        hkdfSha256(
            ikm = pairingKey,
            salt = (SALT_PREFIX + macDeviceId + androidDeviceId).toByteArray(Charsets.UTF_8),
            info = AEAD_INFO_BYTES,
            length = AEAD_KEY_LENGTH_BYTES,
        )

    // ---- 纯函数实现，JVM 可测 ----

    /** RFC 5869 HKDF（SHA-256）：extract + expand。 */
    internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(HASH_LENGTH_BYTES) else salt, ikm)
        val output = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (output.size() < length) {
            block = hmacSha256(prk, block + info + byteArrayOf(counter.toByte()))
            output.write(block)
            counter++
        }
        val okm = output.toByteArray()
        return okm.copyOf(length)
    }

    internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** base64url 解码（容忍缺失的 padding）。 */
    internal fun decodeBase64Url(raw: String): ByteArray? = try {
        val padded = when (raw.length % 4) {
            2 -> "$raw=="
            3 -> "$raw="
            else -> raw
        }
        Base64.getUrlDecoder().decode(padded)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** 手工 %XX 解码（不引入 Android Uri，保持 JVM 可测）。 */
    private fun percentDecode(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val value = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (value != null) {
                    out.write(value)
                    i += 3
                    continue
                }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return out.toString("UTF-8")
    }

    const val VERSION = 1
    const val KEY_LENGTH_BYTES = 32
    private const val SCHEME = "luma"
    private const val PAIR_AUTHORITY = "pair"
    private const val SALT_PREFIX = "luma-sync-v1"
    private val AEAD_INFO_BYTES = "luma-aead-v1".toByteArray(Charsets.UTF_8)
    private const val AEAD_KEY_LENGTH_BYTES = 32
    private const val HASH_LENGTH_BYTES = 32
}
