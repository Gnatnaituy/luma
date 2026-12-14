package app.luma.android.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 配对密文明文载荷编解码测试（SyncSettingsStore 的纯逻辑部分，不依赖 Android Context/Keystore）：
 *
 * - 新格式：seedHost/seedPort 与 last-known-good host/port 分开保存并 round-trip；
 * - 旧密文：缺少 seedHost/seedPort 时回退 host/port（旧客户端升级兼容）；
 * - 损坏/非法的 seed 回退 host/port，不影响已配对可用性；
 * - 缺失必需字段或 JSON 损坏 → null（视为未配对）。
 */
class PairedPayloadCodecTest {

    private val key = ByteArray(32) { (it * 5 + 1).toByte() }
    private val keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    private fun info(
        host: String = "10.0.0.9",
        port: Int = 1111,
        seedHost: String = "192.168.1.5",
        seedPort: Int = 47821,
    ): SyncSettingsStore.PairedInfo = SyncSettingsStore.PairedInfo(
        host = host,
        port = port,
        macDeviceId = "mac-1234",
        key = key,
        token = "token-abc",
        myDeviceId = "android-1",
        deviceName = "Pixel 8",
        seedHost = seedHost,
        seedPort = seedPort,
    )

    @Test
    fun newPayloadRoundTripsLastKnownAndSeed() {
        val original = info()

        val encoded = SyncSettingsStore.encodePairedPayload(original)
        assertTrue("新格式写出 seed 字段", encoded.contains("\"seedHost\""))
        assertTrue(encoded.contains("\"seedPort\""))

        val decoded = SyncSettingsStore.decodePairedPayload(encoded)
        assertEquals(original, decoded)
        assertArrayEquals(key, decoded!!.key)
        assertEquals("10.0.0.9", decoded.host)
        assertEquals(1111, decoded.port)
        assertEquals("192.168.1.5", decoded.seedHost)
        assertEquals(47821, decoded.seedPort)
    }

    @Test
    fun oldPayloadWithoutSeedFieldsFallsBackToHostAndPort() {
        // 旧版客户端落盘的明文 JSON：只有 host/port，没有 seedHost/seedPort。
        val oldJson = """
            {
              "host": "192.168.1.5",
              "port": 47821,
              "macDeviceId": "mac-1234",
              "keyBase64Url": "$keyBase64Url",
              "token": "token-abc",
              "myDeviceId": "android-1",
              "deviceName": "Pixel 8"
            }
        """.trimIndent()

        val decoded = SyncSettingsStore.decodePairedPayload(oldJson)
        assertEquals("192.168.1.5", decoded!!.host)
        assertEquals(47821, decoded.port)
        assertEquals("旧密文 seedHost 回退 host", "192.168.1.5", decoded.seedHost)
        assertEquals("旧密文 seedPort 回退 port", 47821, decoded.seedPort)
        assertArrayEquals(key, decoded.key)
    }

    @Test
    fun corruptedSeedFallsBackToHostAndPort() {
        val partialSeedHostOnly = """
            {
              "host": "10.0.0.9",
              "port": 1111,
              "macDeviceId": "mac-1234",
              "keyBase64Url": "$keyBase64Url",
              "token": "token-abc",
              "myDeviceId": "android-1",
              "deviceName": "Pixel 8",
              "seedHost": "192.168.1.5"
            }
        """.trimIndent()
        val decodedHostOnly = SyncSettingsStore.decodePairedPayload(partialSeedHostOnly)!!
        assertEquals("192.168.1.5", decodedHostOnly.seedHost)
        assertEquals("seedPort 缺失回退 port", 1111, decodedHostOnly.seedPort)

        // 公网 seedHost、越界 seedPort → 都回退 host/port。
        val illegalSeed = """
            {
              "host": "10.0.0.9",
              "port": 1111,
              "macDeviceId": "mac-1234",
              "keyBase64Url": "$keyBase64Url",
              "token": "token-abc",
              "myDeviceId": "android-1",
              "deviceName": "Pixel 8",
              "seedHost": "8.8.8.8",
              "seedPort": 0
            }
        """.trimIndent()
        val decodedIllegal = SyncSettingsStore.decodePairedPayload(illegalSeed)!!
        assertEquals("10.0.0.9", decodedIllegal.seedHost)
        assertEquals(1111, decodedIllegal.seedPort)

        // 回环/带 scope 的 seedHost 同样不可用 → 回退 host。
        val loopbackSeed = illegalSeed.replace("\"8.8.8.8\"", "\"127.0.0.1\"").replace("\"seedPort\": 0", "\"seedPort\": 47821")
        val decodedLoopback = SyncSettingsStore.decodePairedPayload(loopbackSeed)!!
        assertEquals("10.0.0.9", decodedLoopback.seedHost)
        assertEquals(47821, decodedLoopback.seedPort)
    }

    @Test
    fun malformedOrIncompletePayloadReturnsNull() {
        assertNull("非法 JSON", SyncSettingsStore.decodePairedPayload("not json"))
        assertNull("空对象", SyncSettingsStore.decodePairedPayload("{}"))
        val valid = SyncSettingsStore.encodePairedPayload(info())
        listOf("host", "port", "macDeviceId", "keyBase64Url", "token", "myDeviceId", "deviceName").forEach { field ->
            val broken = valid.replace(Regex("\"$field\"\\s*:\\s*(\"[^\"]*\"|[0-9]+),?"), "")
            assertNull("缺 $field 应返回 null", SyncSettingsStore.decodePairedPayload(broken))
        }
        // key 长度不是 32 字节 → null。
        val shortKey = valid.replace(keyBase64Url, Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(30)))
        assertNull("key 非 32 字节应返回 null", SyncSettingsStore.decodePairedPayload(shortKey))
        assertFalse(valid.isEmpty())
    }
}
