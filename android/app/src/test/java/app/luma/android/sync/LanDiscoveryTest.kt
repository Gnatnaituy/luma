package app.luma.android.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * 局域网发现纯规则测试（task-4 / docs/sync-protocol.md §1 发现契约）：
 *
 * - 服务类型 / 实例名 / TXT 构造与解析（含尾部 NUL、未知键、无密钥无端口）；
 * - TXT 身份匹配（id 必须等于已配对 macDeviceId；role 缺省或 mac）；
 * - 地址过滤与排序（IPv4 非链路本地优先，跳过 scoped IPv6 / 回环 / 公网）；
 * - 候选回退顺序（发现 ≤2 → last-known → seed）、去重、校验、上限 4；
 * - 可操作错误文案与 URL 拼装。
 */
class LanDiscoveryTest {

    // ---- 发现契约 ----

    @Test
    fun serviceTypeFollowsContract() {
        assertEquals("_luma._tcp", LanDiscovery.SERVICE_TYPE)
        assertFalse("不带 .local", LanDiscovery.SERVICE_TYPE.contains(".local"))
        assertFalse("不带尾点", LanDiscovery.SERVICE_TYPE.endsWith("."))
    }

    @Test
    fun serviceNameUsesFirstEightCharsOfDeviceId() {
        assertEquals(
            "Luma-12345678",
            LanDiscovery.serviceName("12345678-90ab-cdef-1234-567890abcdef"),
        )
        assertEquals("Luma-abc", LanDiscovery.serviceName("abc"))
        assertEquals("Luma-", LanDiscovery.serviceName(""))
    }

    @Test
    fun buildTxtFollowsContractWithoutPortOrSecrets() {
        val macId = "aaaaaaaa-0000-0000-0000-000000000001"
        val txt = LanDiscovery.buildTxt(macId, LanDiscovery.ROLE_MAC)

        assertEquals(
            linkedMapOf(
                "txtvers" to "1",
                "v" to "1",
                "proto" to "1",
                "id" to macId,
                "role" to "mac",
            ),
            txt,
        )
        assertEquals(setOf("txtvers", "v", "proto", "id", "role"), txt.keys)
        assertFalse("端口在 SRV，不写 TXT", txt.containsKey("port"))
        assertFalse("TXT 不含密钥", txt.keys.any { it.contains("key", ignoreCase = true) || it.contains("token", ignoreCase = true) })
    }

    @Test
    fun encodeAndParseTxtRoundTrip() {
        val deviceId = "android-1234"
        val encoded = LanDiscovery.encodeTxt(deviceId, LanDiscovery.ROLE_ANDROID)
        assertEquals("1", String(encoded.getValue("txtvers"), Charsets.UTF_8))
        assertEquals(deviceId, String(encoded.getValue("id"), Charsets.UTF_8))
        assertEquals("android", String(encoded.getValue("role"), Charsets.UTF_8))
        assertEquals(
            LanDiscovery.buildTxt(deviceId, LanDiscovery.ROLE_ANDROID),
            LanDiscovery.parseTxt(encoded),
        )
    }

    @Test
    fun parseTxtToleratesTrailingNulEmptyKeysAndUnknownKeys() {
        val raw = linkedMapOf(
            "id" to "mac-1\u0000".toByteArray(Charsets.UTF_8),
            "role" to "mac\u0000".toByteArray(Charsets.UTF_8),
            "v" to "1".toByteArray(Charsets.UTF_8),
            "future" to "x\u0000\u0000".toByteArray(Charsets.UTF_8),
            "" to "ignored".toByteArray(Charsets.UTF_8),
        )
        val parsed = LanDiscovery.parseTxt(raw)
        assertEquals("mac-1", parsed["id"])
        assertEquals("mac", parsed["role"])
        assertEquals("1", parsed["v"])
        assertEquals("未知键原样保留", "x", parsed["future"])
        assertFalse("空键忽略", parsed.containsKey(""))

        // DNS-SD key 大小写不敏感：统一转小写后仍能匹配（与 Mac 端解析一致）。
        val upper = LanDiscovery.parseTxt(
            mapOf(
                "ID" to "mac-1".toByteArray(Charsets.UTF_8),
                "Role" to "MAC".toByteArray(Charsets.UTF_8),
            )
        )
        assertEquals(mapOf("id" to "mac-1", "role" to "MAC"), upper)
        assertTrue("大小写不同的 TXT key 也能匹配", LanDiscovery.matchesMac(upper, "mac-1"))
    }

    // ---- 身份匹配 ----

    @Test
    fun matchesMacRequiresIdAndMacOrAbsentRole() {
        val macId = "aaaaaaaa-0000-0000-0000-000000000001"
        val matching = LanDiscovery.buildTxt(macId, LanDiscovery.ROLE_MAC)

        assertTrue("id 匹配 + role=mac", LanDiscovery.matchesMac(matching, macId))
        assertTrue("role 缺省可接受", LanDiscovery.matchesMac(mapOf("id" to macId), macId))
        assertTrue("role 为空可接受", LanDiscovery.matchesMac(mapOf("id" to macId, "role" to ""), macId))
        assertTrue("role 大小写容错", LanDiscovery.matchesMac(mapOf("id" to macId, "role" to "MAC"), macId))
        assertTrue("id 去空白后匹配", LanDiscovery.matchesMac(mapOf("id" to " $macId ", "role" to "mac"), macId))

        assertFalse("role=android 拒绝", LanDiscovery.matchesMac(LanDiscovery.buildTxt(macId, LanDiscovery.ROLE_ANDROID), macId))
        assertFalse("role 其它值拒绝", LanDiscovery.matchesMac(mapOf("id" to macId, "role" to "phone"), macId))
        assertFalse("id 不匹配拒绝（即使 role=mac）", LanDiscovery.matchesMac(matching, "bbbbbbbb-0000-0000-0000-000000000002"))
        assertFalse("缺 id 拒绝", LanDiscovery.matchesMac(mapOf("role" to "mac"), macId))
        assertFalse("已配对 id 为空拒绝", LanDiscovery.matchesMac(matching, ""))
    }

    // ---- 地址过滤与排序 ----

    @Test
    fun normalizeHostNormalizesAndRejectsIllegalAddresses() {
        assertEquals("192.168.1.5", LanDiscovery.normalizeHost(" 192.168.1.5 "))
        assertEquals("fd00::1", LanDiscovery.normalizeHost("[FD00::1]"))
        assertEquals("192.168.1.5", LanDiscovery.normalizeHost("::FFFF:192.168.1.5"))
        assertEquals("fe80::1", LanDiscovery.normalizeHost("fe80::1"))

        listOf(
            "",
            "   ",
            "fe80::1%wlan0", // scoped IPv6
            "127.0.0.1", // 回环
            "127.8.8.8",
            "::1",
            "8.8.8.8", // 公网
            "172.32.0.1",
            "2001:4860:4860::8888",
            "example.com",
            "192.168.1.999",
            "0.0.0.0",
            "[192.168.1.5",
        ).forEach { raw ->
            assertNull("应拒绝 $raw", LanDiscovery.normalizeHost(raw))
        }
        assertTrue("CGNAT 允许（Pairing.isLocalHost 规则）", LanDiscovery.normalizeHost("100.64.1.2") == "100.64.1.2")
    }

    @Test
    fun selectHostAddressesPrefersIpv4ThenUlaThenLinkLocal() {
        val selected = LanDiscovery.selectHostAddresses(
            listOf(
                "fe80::1", // IPv6 链路本地 → 最后
                "169.254.10.2", // IPv4 链路本地 → 倒数第二档
                "fd12:3456::1", // IPv6 ULA
                "192.168.1.20", // IPv4
                "10.0.0.7", // IPv4
                "fe80::1%wlan0", // scoped → 跳过
                "127.0.0.1", // 回环 → 跳过
                "::1", // 回环 → 跳过
                "8.8.8.8", // 公网 → 跳过
                "example.com", // 主机名 → 跳过
                "192.168.1.20", // 重复
                "::ffff:192.168.1.30", // IPv4-mapped → 归一为 IPv4
                "[fd12:3456::2]", // 方括号 → ULA
                "FD12:3456::3", // 大写 → 小写 ULA
            )
        )
        assertEquals(
            listOf(
                // IPv4 非链路本地：同档保持 NSD 输入顺序。
                "192.168.1.20",
                "10.0.0.7",
                "192.168.1.30",
                "fd12:3456::1",
                "fd12:3456::2",
                "fd12:3456::3",
                "169.254.10.2",
                "fe80::1",
            ),
            selected,
        )
    }

    @Test
    fun selectHostAddressesSkipsOnlyInvalidAndKeepsInputOrderWithinRank() {
        assertEquals(
            listOf("192.168.1.8", "192.168.1.3"),
            LanDiscovery.selectHostAddresses(listOf("192.168.1.8", "192.168.1.3")),
        )
        assertEquals(emptyList<String>(), LanDiscovery.selectHostAddresses(listOf("127.0.0.1", "8.8.8.8", "fe80::1%en0")))
    }

    @Test
    fun endpointsForServiceChecksIdentityPortAndHosts() {
        val macId = "aaaaaaaa-0000-0000-0000-000000000001"
        val txt = LanDiscovery.buildTxt(macId, LanDiscovery.ROLE_MAC)
        val hosts = listOf("fe80::1%wlan0", "10.0.0.8", "192.168.1.5", "10.0.0.9")

        // 最多 2 个端点；IPv4 内部保持输入顺序；scoped 被过滤。
        assertEquals(
            listOf(LanEndpoint("10.0.0.8", 47821), LanEndpoint("192.168.1.5", 47821)),
            LanDiscovery.endpointsForService(txt, 47821, hosts, macId),
        )
        assertEquals(
            listOf(LanEndpoint("10.0.0.8", 47821)),
            LanDiscovery.endpointsForService(txt, 47821, listOf("10.0.0.8"), macId),
        )
        // 端口非法 / 身份不匹配 / role=android 均不产生端点。
        assertEquals(emptyList<LanEndpoint>(), LanDiscovery.endpointsForService(txt, 0, hosts, macId))
        assertEquals(emptyList<LanEndpoint>(), LanDiscovery.endpointsForService(txt, 65536, hosts, macId))
        assertEquals(emptyList<LanEndpoint>(), LanDiscovery.endpointsForService(txt, 47821, hosts, "other-mac"))
        assertEquals(
            emptyList<LanEndpoint>(),
            LanDiscovery.endpointsForService(LanDiscovery.buildTxt(macId, LanDiscovery.ROLE_ANDROID), 47821, hosts, macId),
        )
        // 只有链路本地时仍保留（低优先级回退），回环/scoped 不产生端点。
        assertEquals(
            listOf(LanEndpoint("169.254.1.2", 1)),
            LanDiscovery.endpointsForService(txt, 1, listOf("169.254.1.2"), macId),
        )
        assertEquals(emptyList<LanEndpoint>(), LanDiscovery.endpointsForService(txt, 1, listOf("127.0.0.1"), macId))
    }

    // ---- 候选回退链 ----

    @Test
    fun orderCandidatesFollowsDiscoveredThenLastKnownThenSeed() {
        val discovered = listOf(LanEndpoint("10.0.0.8", 47821), LanEndpoint("192.168.1.5", 47821))
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)

        assertEquals(
            discovered + lastKnown + seed,
            LanDiscovery.orderCandidates(discovered, lastKnown, seed),
        )
        assertEquals(
            listOf(discovered[0], lastKnown, seed),
            LanDiscovery.orderCandidates(listOf(discovered[0]), lastKnown, seed),
        )
        // 发现为空时直接 last-known → seed。
        assertEquals(listOf(lastKnown, seed), LanDiscovery.orderCandidates(emptyList(), lastKnown, seed))
        // 无 last-known（配对阶段）→ 发现 → seed。
        assertEquals(listOf(discovered[0], seed), LanDiscovery.orderCandidates(listOf(discovered[0]), null, seed))
    }

    @Test
    fun orderCandidatesDeduplicatesAcrossSources() {
        val shared = LanEndpoint("10.0.0.8", 47821)
        assertEquals(
            listOf(shared),
            LanDiscovery.orderCandidates(listOf(shared), shared, shared),
        )
        // 同 host 不同 port 视为不同端点。
        assertEquals(
            listOf(shared, LanEndpoint("10.0.0.8", 47822)),
            LanDiscovery.orderCandidates(listOf(shared), LanEndpoint("10.0.0.8", 47822), null),
        )
        // 规范化后去重（IPv6 大小写 / 方括号；IPv4-mapped）。
        assertEquals(
            listOf(LanEndpoint("fd00::1", 47821)),
            LanDiscovery.orderCandidates(
                discovered = listOf(LanEndpoint("[FD00::1]", 47821)),
                lastKnown = LanEndpoint("fd00::1", 47821),
                seed = null,
            ),
        )
        assertEquals(
            listOf(LanEndpoint("192.168.1.5", 47821)),
            LanDiscovery.orderCandidates(
                discovered = emptyList(),
                lastKnown = LanEndpoint("::ffff:192.168.1.5", 47821),
                seed = LanEndpoint("192.168.1.5", 47821),
            ),
        )
    }

    @Test
    fun orderCandidatesCapsDiscoveredAtTwoAndTotalAtFour() {
        val discovered = listOf(
            LanEndpoint("10.0.0.1", 47821),
            LanEndpoint("10.0.0.2", 47821),
            LanEndpoint("10.0.0.3", 47821),
        )
        val lastKnown = LanEndpoint("192.168.1.5", 47821)
        val seed = LanEndpoint("192.168.1.9", 47821)

        val ordered = LanDiscovery.orderCandidates(discovered, lastKnown, seed)
        assertEquals(
            listOf(
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("10.0.0.2", 47821),
                lastKnown,
                seed,
            ),
            ordered,
        )
        assertEquals("总数上限 4", 4, ordered.size)
        assertFalse("第 3 个发现端点被丢弃", ordered.contains(LanEndpoint("10.0.0.3", 47821)))

        // 非法/重复的发现项不占用「发现 ≤2」名额。
        val withNoise = listOf(
            LanEndpoint("8.8.8.8", 47821), // 公网 → 过滤
            LanEndpoint("127.0.0.1", 47821), // 回环 → 过滤
            LanEndpoint("10.0.0.1", 47821),
            LanEndpoint("10.0.0.1", 47821), // 重复
            LanEndpoint("10.0.0.2", 47821),
            LanEndpoint("10.0.0.3", 47821),
        )
        assertEquals(
            listOf(
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("10.0.0.2", 47821),
                lastKnown,
                seed,
            ),
            LanDiscovery.orderCandidates(withNoise, lastKnown, seed),
        )
    }

    @Test
    fun orderCandidatesSkipsInvalidLastKnownAndSeed() {
        val discovered = listOf(LanEndpoint("10.0.0.8", 47821))

        // 公网 / 回环 / scoped IPv6 / 非法端口一律丢弃。
        val invalidLastKnown = listOf(
            LanEndpoint("8.8.8.8", 47821),
            LanEndpoint("127.0.0.1", 47821),
            LanEndpoint("fe80::1%wlan0", 47821),
            LanEndpoint("192.168.1.5", 0),
            LanEndpoint("192.168.1.5", 65536),
            LanEndpoint("", 47821),
        )
        invalidLastKnown.forEach { bad ->
            assertEquals("非法 last-known 应丢弃：$bad", discovered, LanDiscovery.orderCandidates(discovered, bad, null))
        }
        listOf(
            LanEndpoint("8.8.8.8", 47821),
            LanEndpoint("::1", 47821),
            LanEndpoint("fe80::1%wlan0", 47821),
            LanEndpoint("192.168.1.5", 0),
            LanEndpoint("192.168.1.5", 65536),
        ).forEach { bad ->
            assertEquals("非法 seed 应丢弃：$bad", discovered, LanDiscovery.orderCandidates(discovered, null, bad))
        }

        assertEquals(emptyList<LanEndpoint>(), LanDiscovery.orderCandidates(emptyList(), null, null))
        assertEquals(
            listOf(LanEndpoint("192.168.1.5", 47821)),
            LanDiscovery.orderCandidates(emptyList(), null, LanEndpoint("192.168.1.5", 47821)),
        )
    }

    // ---- URL 与错误文案 ----

    @Test
    fun httpBaseUrlBracketsIpv6Literals() {
        assertEquals("http://192.168.1.5:47821", LanDiscovery.httpBaseUrl("192.168.1.5", 47821))
        assertEquals("http://[fd00::1]:47821", LanDiscovery.httpBaseUrl("fd00::1", 47821))
        assertEquals("http://[fd00::1]:47821", LanDiscovery.httpBaseUrl("[fd00::1]", 47821))
    }

    @Test
    fun failureMessagesAreActionable() {
        val allFailed = LanDiscovery.allCandidatesFailedMessage(3)
        assertTrue(allFailed.contains("无法连接 Mac"))
        assertTrue(allFailed.contains("已尝试 3 个地址"))
        assertTrue(allFailed.contains("同一 Wi-Fi"))
        assertTrue(allFailed.contains("访客/AP 隔离"))
        assertTrue(allFailed.contains("Mac 端已开启局域网同步"))
        assertTrue(allFailed.contains("关闭 VPN"))
        assertTrue(allFailed.contains("Android 模拟器不支持 mDNS"))
        assertTrue(allFailed.contains("OPPO/一加/vivo"))
        assertTrue(allFailed.contains("本地网络"))

        val noCandidate = LanDiscovery.noCandidateMessage()
        assertTrue(noCandidate.contains("无法连接 Mac"))
        assertTrue(noCandidate.contains("没有可用的局域网地址"))
    }

    @Test
    fun shouldRetryNextCandidateOnlyForNetworkErrors() {
        assertTrue(
            "网络错误才换候选",
            LanDiscovery.shouldRetryNextCandidate(SyncException.Network(IOException("refused"))),
        )
        assertFalse("401 不换候选", LanDiscovery.shouldRetryNextCandidate(SyncException.Unauthorized()))
        assertFalse("403 不换候选", LanDiscovery.shouldRetryNextCandidate(SyncException.BadResponse(403, "pair rejected")))
        assertFalse("400 不换候选", LanDiscovery.shouldRetryNextCandidate(SyncException.BadResponse(400, "bad request")))
        assertFalse("协议不兼容不换候选", LanDiscovery.shouldRetryNextCandidate(SyncException.UnsupportedProtocol(2)))
        assertFalse("解密失败不换候选", LanDiscovery.shouldRetryNextCandidate(SyncException.Crypto("decrypt failed")))
    }

    @Test
    fun allCandidatesFailedKeepsLastCauseAndOverridesMessage() {
        val cause = IOException("connection refused")
        val network = SyncException.Network(cause)
        assertEquals("网络错误：connection refused", network.message)
        assertEquals(cause, network.cause)

        val exhausted = LanDiscovery.allCandidatesFailed(2, network)
        assertEquals(LanDiscovery.allCandidatesFailedMessage(2), exhausted.message)
        assertEquals("最后一次 IO 原因保留在 cause 中", cause, exhausted.cause)

        val timeout = SyncException.Network(SocketTimeoutException("connect timed out"))
        assertTrue(timeout.message!!.contains("连接超时"))
        assertTrue(timeout.message!!.contains("同一 Wi-Fi"))
        assertTrue(timeout.message!!.contains("OPPO/一加/vivo"))

        val noCandidate = LanDiscovery.noCandidateFailure()
        assertEquals(LanDiscovery.noCandidateMessage(), noCandidate.message)
    }

    // ---- PairedInfo seed 兼容 ----

    @Test
    fun pairedInfoSeedDefaultsToHostAndPort() {
        val legacy = SyncSettingsStore.PairedInfo(
            host = "192.168.1.5",
            port = 47821,
            macDeviceId = "mac-1",
            key = ByteArray(32) { 1 },
            token = "token",
            myDeviceId = "android-1",
            deviceName = "Pixel 8",
        )
        assertEquals("旧构造 seedHost 默认 = host", "192.168.1.5", legacy.seedHost)
        assertEquals("旧构造 seedPort 默认 = port", 47821, legacy.seedPort)

        val explicit = legacy.copy(seedHost = "192.168.1.5", seedPort = 47821)
        assertEquals("seed 参与 equals", legacy, explicit)
        assertEquals("seed 参与 hashCode", legacy.hashCode(), explicit.hashCode())

        // 只更新 last-known-good 时 seed 保留原值。
        val updated = legacy.copy(host = "10.0.0.9", port = 50000)
        assertEquals("10.0.0.9", updated.host)
        assertEquals("192.168.1.5", updated.seedHost)
        assertEquals(47821, updated.seedPort)
        assertEquals(LanEndpoint("10.0.0.9", 50000), updated.lastKnownEndpoint())
        assertEquals(LanEndpoint("192.168.1.5", 47821), updated.seedEndpoint())
    }
}
