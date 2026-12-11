package app.luma.android.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 配对纯函数测试（契约 §3.8 / 协议 §2–§3）。
 *
 * - URI 解析 round-trip 与非法输入拒绝；
 * - proof 用固定已知向量（自算）+ 测试内独立 HMAC 实现双重验证；
 * - HKDF 用 RFC 5869 官方向量（A.1/A.3）验证参考实现，
 *   再对 Pairing.deriveAeadKey 做协议参数一致性断言。
 */
class PairingTest {

    // ---- URI 解析 ----

    @Test
    fun parseRoundTrip() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        val macDeviceId = "aaaaaaaa-0000-0000-0000-000000000001"
        val uri = "luma://pair?v=1&host=192.168.1.5&port=45678&key=$keyBase64Url&mac=$macDeviceId"

        val invite = Pairing.parse(uri)

        assertNotNull(invite)
        assertEquals("192.168.1.5", invite!!.host)
        assertEquals(45678, invite.port)
        assertArrayEquals(key, invite.key)
        assertEquals(macDeviceId, invite.macDeviceId)
    }

    @Test
    fun parseAcceptsUppercaseSchemeAndUrlEncodedHost() {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        val invite = Pairing.parse("LUMA://pair?v=1&host=192%2E168%2E1%2E5&port=1&key=$key&mac=m")
        assertNotNull(invite)
        assertEquals("192.168.1.5", invite!!.host)
    }

    @Test
    fun parseRejectsInvalidUris() {
        val keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        val shortKeyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(30))
        listOf(
            "",                                        // 空
            "::::not-a-uri",                           // 非法 URI
            "https://example.com/pair?v=1",             // scheme 错
            "luma://other?v=1&host=h&port=1&key=$keyBase64Url&mac=m", // authority 非 pair
            "luma://pair?v=2&host=h&port=1&key=$keyBase64Url&mac=m", // 版本不支持
            "luma://pair?host=h&port=1&key=$keyBase64Url&mac=m",     // 缺 v
            "luma://pair?v=1&port=1&key=$keyBase64Url&mac=m",        // 缺 host
            "luma://pair?v=1&host=&port=1&key=$keyBase64Url&mac=m",  // 空 host
            "luma://pair?v=1&host=h&port=0&key=$keyBase64Url&mac=m", // 端口越界（0）
            "luma://pair?v=1&host=h&port=65536&key=$keyBase64Url&mac=m", // 端口越界
            "luma://pair?v=1&host=h&port=abc&key=$keyBase64Url&mac=m",  // 端口非数字
            "luma://pair?v=1&host=h&port=1&mac=m",      // 缺 key
            "luma://pair?v=1&host=h&port=1&key=$shortKeyBase64Url&mac=m", // key 非 32 字节
            "luma://pair?v=1&host=h&port=1&key=not-base64!!&mac=m",     // key 非法编码
            "luma://pair?v=1&host=h&port=1&key=$keyBase64Url",          // 缺 mac
        ).forEach { uri ->
            assertNull("应拒绝 URI：$uri", Pairing.parse(uri))
        }
    }

    @Test
    fun parseRejectsPublicAndHostnameHosts() {
        val keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        listOf("8.8.8.8", "example.com", "2001:4860:4860::8888").forEach { host ->
            assertNull(
                "明文 HTTP 只允许局域网地址，应拒绝 $host",
                Pairing.parse("luma://pair?v=1&host=$host&port=1&key=$keyBase64Url&mac=m"),
            )
        }
    }

    @Test
    fun isLocalHostClassifiesPrivateAndPublicAddresses() {
        listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.5", "169.254.1.1", "::1", "fe80::1", "fd00::1")
            .forEach { assertTrue("应接受局域网地址 $it", Pairing.isLocalHost(it)) }
        listOf("8.8.8.8", "172.32.0.1", "2001:4860:4860::8888", "example.com")
            .forEach { assertFalse("应拒绝公网/主机名 $it", Pairing.isLocalHost(it)) }
    }

    // ---- proof ----

    @Test
    fun proofKnownVector() {
        // key = 32 字节全零；message = "d1\nPixel 8\nandroid"。
        // 向量由独立 Python hmac 实现预先算出（已知向量自算）。
        val proof = Pairing.proof(key = ByteArray(32), deviceId = "d1", deviceName = "Pixel 8", platform = "android")
        assertEquals(
            "a4f7718062c59bd3ea0e117ae61b0b1adc7103d7f615b8b94865bf8c8402c352",
            proof.toHex(),
        )
    }

    @Test
    fun proofMatchesIndependentHmacImplementation() {
        val key = ByteArray(32) { (it * 13 + 1).toByte() }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val expected = mac.doFinal("dev-id\n某设备 8\nandroid".toByteArray(Charsets.UTF_8))
        assertArrayEquals(
            expected,
            Pairing.proof(key, deviceId = "dev-id", deviceName = "某设备 8", platform = "android"),
        )
    }

    // ---- HKDF-SHA256 ----

    @Test
    fun referenceHkdfMatchesRfc5869Vectors() {
        // RFC 5869 A.1：HKDF-SHA256，IKM=0x0b*22，salt=0x00..0x0c，info=0xf0..0xf9，L=42。
        val okm1 = referenceHkdf(
            ikm = ByteArray(22) { 0x0b },
            salt = ByteArray(13) { it.toByte() },
            info = ByteArray(10) { (0xf0 + it).toByte() },
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865",
            okm1.toHex(),
        )
        // RFC 5869 A.3：零长 salt/info（等价于 HashLen 个零）。
        val okm3 = referenceHkdf(ikm = ByteArray(22) { 0x0b }, salt = ByteArray(0), info = ByteArray(0), length = 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31" +
                "b8a11f5c5ee1879ec3454e5f3c738d2d" +
                "9d201395faa4b61a96c8",
            okm3.toHex(),
        )
    }

    @Test
    fun deriveAeadKeyMatchesReferenceAndKnownVector() {
        // 向量：key=0^32，mac="m1"，android="a1"（独立 Python hkdf 预先算出）。
        val derived = Pairing.deriveAeadKey(pairingKey = ByteArray(32), macDeviceId = "m1", androidDeviceId = "a1")
        assertEquals(32, derived.size)
        assertEquals("1de9c5c85fcbfde58d8a4be552cd1a3cc57098932ee58fdfb047ed3b1ff8257f", derived.toHex())

        // 与测试内参考实现（已通过 RFC 向量验证）在协议参数下一致。
        val reference = referenceHkdf(
            ikm = ByteArray(32),
            salt = "luma-sync-v1m1a1".toByteArray(Charsets.UTF_8),
            info = "luma-aead-v1".toByteArray(Charsets.UTF_8),
            length = 32,
        )
        assertArrayEquals(reference, derived)
    }

    // ---- helpers ----

    /** RFC 5869 参考实现（extract + expand），独立于 Pairing 的实现。 */
    private fun referenceHkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        var block = ByteArray(0)
        val output = ByteArrayOutputStream()
        var counter = 1
        while (output.size() < length) {
            block = hmac(prk, block + info + byteArrayOf(counter.toByte()))
            output.write(block)
            counter++
        }
        return output.toByteArray().copyOf(length)
    }

    private fun ByteArray.toHex(): String =
        joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
}
