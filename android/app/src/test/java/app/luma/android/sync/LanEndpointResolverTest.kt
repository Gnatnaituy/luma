package app.luma.android.sync

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 候选解析器测试（注入 fake discovery，不依赖 Android NSD）：
 *
 * - 候选顺序：发现 → last-known-good → 配对初始地址（seed）；
 * - 发现异常/超时降级为回退链，不抛异常；
 * - 发现结果同样要过滤（公网/回环/scoped）、去重、最多 2 个；
 * - 配对阶段候选：按 invite.macDeviceId 发现 → invite 初始地址；无 resolver 时仅 invite；
 * - PairedInfo 的 seed 默认值 / 显式值在 candidatesFor 中的使用。
 */
class LanEndpointResolverTest {

    private class FakeDiscovery(
        private val block: suspend (String) -> List<LanEndpoint>,
    ) : LanEndpointDiscovery {
        val calls = mutableListOf<String>()

        override suspend fun discoverMac(macDeviceId: String): List<LanEndpoint> {
            calls += macDeviceId
            return block(macDeviceId)
        }
    }

    /** 记录并发进入发现会话的峰值数量，用于验证 Mutex 串行化与短缓存合并。 */
    private class ProbeDiscovery(private val delayMs: Long) : LanEndpointDiscovery {
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)

        override suspend fun discoverMac(macDeviceId: String): List<LanEndpoint> {
            calls.incrementAndGet()
            val current = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, current) }
            try {
                delay(delayMs)
                return listOf(LanEndpoint("10.0.0.8", 47821))
            } finally {
                active.decrementAndGet()
            }
        }
    }

    private fun pairedInfo(
        host: String = "10.0.0.9",
        port: Int = 1111,
        seedHost: String? = null,
        seedPort: Int? = null,
    ): SyncSettingsStore.PairedInfo {
        val base = SyncSettingsStore.PairedInfo(
            host = host,
            port = port,
            macDeviceId = "mac-1234",
            key = ByteArray(32) { 7 },
            token = "token",
            myDeviceId = "android-1",
            deviceName = "Pixel 8",
        )
        return if (seedHost == null && seedPort == null) {
            base
        } else {
            base.copy(
                seedHost = seedHost ?: base.seedHost,
                seedPort = seedPort ?: base.seedPort,
            )
        }
    }

    private fun invite(
        host: String = "192.168.1.9",
        port: Int = 47821,
        macDeviceId: String = "mac-1234",
    ): Pairing.Invite = Pairing.Invite(
        host = host,
        port = port,
        key = ByteArray(32) { 3 },
        macDeviceId = macDeviceId,
    )

    // ---- 候选顺序 ----

    @Test
    fun candidatesOrderDiscoveryThenLastKnownThenSeed() = runBlocking {
        val discovery = FakeDiscovery { listOf(LanEndpoint("10.0.0.8", 47821)) }
        val resolver = LanEndpointResolver(discovery)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)

        val candidates = resolver.candidates("mac-1234", lastKnown, seed)

        assertEquals(listOf(LanEndpoint("10.0.0.8", 47821), lastKnown, seed), candidates)
        assertEquals(listOf("mac-1234"), discovery.calls)
    }

    @Test
    fun candidatesForPairedInfoUsesLastKnownAndSeed() = runBlocking {
        val discovery = FakeDiscovery { listOf(LanEndpoint("10.0.0.8", 47821)) }
        val resolver = LanEndpointResolver(discovery)
        val paired = pairedInfo(
            host = "10.0.0.9",
            port = 1111,
            seedHost = "192.168.1.5",
            seedPort = 47821,
        )

        assertEquals(
            listOf(
                LanEndpoint("10.0.0.8", 47821),
                LanEndpoint("10.0.0.9", 1111),
                LanEndpoint("192.168.1.5", 47821),
            ),
            resolver.candidatesFor(paired),
        )
        assertEquals(listOf("mac-1234"), discovery.calls)
    }

    @Test
    fun legacyPairedInfoWithoutSeedFallsBackToHostPort() = runBlocking {
        val resolver = LanEndpointResolver(null)
        val legacy = pairedInfo(host = "192.168.1.5", port = 47821)

        assertEquals(listOf(LanEndpoint("192.168.1.5", 47821)), resolver.candidatesFor(legacy))
    }

    @Test
    fun discoveryFailureFallsBackToLastKnownAndSeed() = runBlocking {
        val discovery = FakeDiscovery { throw IOException("nsd unavailable") }
        val resolver = LanEndpointResolver(discovery)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)

        assertEquals(
            listOf(lastKnown, seed),
            resolver.candidates("mac-1234", lastKnown, seed),
        )
    }

    @Test
    fun discoveryResultsAreFilteredAndCappedAtTwo() = runBlocking {
        val discovery = FakeDiscovery {
            listOf(
                LanEndpoint("8.8.8.8", 47821), // 公网 → 过滤
                LanEndpoint("127.0.0.1", 47821), // 回环 → 过滤
                LanEndpoint("fe80::1%wlan0", 47821), // scoped IPv6 → 过滤
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("10.0.0.2", 47821),
                LanEndpoint("10.0.0.3", 47821), // 超过发现上限 2 → 丢弃
            )
        }
        val resolver = LanEndpointResolver(discovery)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)

        assertEquals(
            listOf(
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("10.0.0.2", 47821),
                lastKnown,
                seed,
            ),
            resolver.candidates("mac-1234", lastKnown, seed),
        )
    }

    @Test
    fun discoveryDeduplicatesAndDropsInvalidOnly() = runBlocking {
        val discovery = FakeDiscovery {
            listOf(
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("10.0.0.1", 47821),
                LanEndpoint("8.8.8.8", 1),
            )
        }
        val resolver = LanEndpointResolver(discovery)

        assertEquals(
            listOf(LanEndpoint("10.0.0.1", 47821)),
            resolver.discoverMac("mac-1234"),
        )
    }

    @Test
    fun candidatesForResolverWithoutDiscoveryUsesFallbacks() = runBlocking {
        val resolver = LanEndpointResolver(null)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)
        assertEquals(listOf(lastKnown, seed), resolver.candidates("mac-1234", lastKnown, seed))
        assertEquals(emptyList<LanEndpoint>(), resolver.discoverMac("mac-1234"))
    }

    @Test
    fun blankMacIdSkipsDiscovery() = runBlocking {
        val discovery = FakeDiscovery { listOf(LanEndpoint("10.0.0.8", 47821)) }
        val resolver = LanEndpointResolver(discovery)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)

        assertEquals(
            listOf(lastKnown),
            resolver.candidates("   ", lastKnown, seed = null),
        )
        assertTrue("deviceId 为空时不应调用 NSD 发现", discovery.calls.isEmpty())
    }

    // ---- 配对阶段候选（发现 → invite） ----

    @Test
    fun pairingCandidatesPreferDiscoveryThenInvite() = runBlocking {
        val discovery = FakeDiscovery { listOf(LanEndpoint("10.0.0.8", 47821)) }
        val resolver = LanEndpointResolver(discovery)
        val invite = invite(host = "192.168.1.9", port = 47821, macDeviceId = "mac-1234")

        assertEquals(
            listOf(LanEndpoint("10.0.0.8", 47821), LanEndpoint("192.168.1.9", 47821)),
            resolvePairingCandidates(invite, resolver),
        )
        assertEquals(listOf("mac-1234"), discovery.calls)
    }

    @Test
    fun pairingCandidatesWithoutResolverUseInviteOnly() = runBlocking {
        val invite = invite(host = "192.168.1.9", port = 47821)
        assertEquals(
            listOf(LanEndpoint("192.168.1.9", 47821)),
            resolvePairingCandidates(invite, null),
        )
    }

    @Test
    fun pairingCandidatesDeduplicateDiscoveredInviteEndpoint() = runBlocking {
        val invite = invite(host = "192.168.1.9", port = 47821)
        val discovery = FakeDiscovery { listOf(LanEndpoint("192.168.1.9", 47821)) }
        val resolver = LanEndpointResolver(discovery)

        assertEquals(
            listOf(LanEndpoint("192.168.1.9", 47821)),
            resolvePairingCandidates(invite, resolver),
        )
    }

    @Test
    fun pairingCandidatesFallBackToInviteWhenDiscoveryFails() = runBlocking {
        val invite = invite(host = "192.168.1.9", port = 47821)
        val discovery = FakeDiscovery { throw IOException("timeout") }
        val resolver = LanEndpointResolver(discovery)

        assertEquals(
            listOf(LanEndpoint("192.168.1.9", 47821)),
            resolvePairingCandidates(invite, resolver),
        )
    }

    @Test
    fun pairingCandidatesRejectNonLocalInviteHost() = runBlocking {
        // 直接构造的 Invite（绕过 Pairing.parse）也不能把公网/回环地址当候选。
        val publicInvite = invite(host = "8.8.8.8", port = 47821)
        assertTrue(resolvePairingCandidates(publicInvite, null).isEmpty())
        val loopbackInvite = invite(host = "127.0.0.1", port = 47821)
        assertTrue(resolvePairingCandidates(loopbackInvite, null).isEmpty())
    }

    // ---- 并发 NSD 会话串行化 + 短缓存 ----

    @Test
    fun concurrentCandidatesNeverOverlapDiscoverySessions() = runBlocking {
        // cacheTtlMs=0 强制两个调用都真正进入发现，验证 Mutex 串行化（不会并发开两个 NSD 会话）。
        val probe = ProbeDiscovery(delayMs = 80)
        val resolver = LanEndpointResolver(probe, cacheTtlMs = 0L)
        val lastKnown = LanEndpoint("192.168.1.9", 47821)
        val seed = LanEndpoint("172.16.0.2", 5000)

        val results = coroutineScope {
            val first = async { resolver.candidates("mac-1234", lastKnown, seed) }
            val second = async { resolver.candidates("mac-1234", lastKnown, seed) }
            listOf(first.await(), second.await())
        }

        assertEquals("同一时刻至多一个发现会话（API<34 resolveService 单槽）", 1, probe.maxActive.get())
        assertEquals("不缓存时两个调用各自发现一次", 2, probe.calls.get())
        assertEquals(results[0], results[1])
        assertEquals(listOf(LanEndpoint("10.0.0.8", 47821), lastKnown, seed), results[0])
    }

    @Test
    fun defaultShortCacheCoalescesConcurrentDiscoveryForSameMac() = runBlocking {
        val probe = ProbeDiscovery(delayMs = 60)
        val resolver = LanEndpointResolver(probe)

        val results = coroutineScope {
            val first = async { resolver.candidates("mac-1234", null, null) }
            val second = async { resolver.candidates("mac-1234", null, null) }
            listOf(first.await(), second.await())
        }

        assertEquals("发现会话仍串行", 1, probe.maxActive.get())
        assertEquals("1s 内同设备结果合并为一次发现", 1, probe.calls.get())
        assertEquals(listOf(LanEndpoint("10.0.0.8", 47821)), results[0])
        assertEquals(results[0], results[1])
    }

    @Test
    fun shortCacheExpiresAndIsScopedToMacDeviceId() = runBlocking {
        val probe = ProbeDiscovery(delayMs = 0)
        val resolver = LanEndpointResolver(probe, cacheTtlMs = 30L)

        resolver.discoverMac("mac-1")
        resolver.discoverMac("mac-1")
        assertEquals("缓存有效期内复用", 1, probe.calls.get())

        delay(60)
        resolver.discoverMac("mac-1")
        assertEquals("缓存过期后重新发现（不做长期缓存，切网可刷新）", 2, probe.calls.get())

        resolver.discoverMac("mac-2")
        assertEquals("不同 deviceId 不共用缓存", 3, probe.calls.get())
    }
}
