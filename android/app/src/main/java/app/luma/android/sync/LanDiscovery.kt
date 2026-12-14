package app.luma.android.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * 局域网发现纯规则（Bonjour / Android NSD，契约见 docs/sync-protocol.md §1）。
 *
 * 发现契约（两端一致）：
 * - DNS-SD 服务类型：`_luma._tcp`（不带 `.local` / 尾点）；
 * - 实例名：`Luma-<deviceId 前 8 位>`（仅用于展示与排查；身份一律以 TXT `id` 为准）；
 * - TXT：`txtvers=1`、`v=1`、`proto=1`、`id=<deviceId>`、`role=mac|android`；
 *   端口由 SRV 携带（不写 TXT），TXT 不含任何密钥。
 *
 * 本文件只放 JVM 可测的纯规则、数据结构与候选解析器；Android NSD 实现在
 * [NsdMacEndpointDiscovery]（发现）与 [LanServiceAdvertiser]（广告）。
 *
 * 寻址回退链（配对 / 同步 / 传输一致）：
 * 发现（最多 2 个）→ 最近成功端点 last-known-good → 配对初始地址 seed（去重、校验、最多 4 个）。
 * 只有网络错误才切换候选；401 / 协议 / 解密错误不换地址。
 */
object LanDiscovery {

    /** DNS-SD 服务类型：不带 `.local` 与末尾点（discoverServices / registerService 均用此值）。 */
    const val SERVICE_TYPE = "_luma._tcp"

    /** 实例名前缀：`Luma-<deviceId 前 8 位>`。 */
    const val SERVICE_NAME_PREFIX = "Luma-"
    const val SERVICE_NAME_DEVICE_ID_LENGTH = 8

    /** TXT 版本号（`txtvers=1`、`v=1`、`proto=1`）。 */
    const val TXT_VERSION = 1
    const val ROLE_MAC = "mac"
    const val ROLE_ANDROID = "android"

    /** 单次发现总预算（毫秒）：超时后按已发现结果 + 回退链继续，不无限等待。 */
    const val DISCOVERY_TIMEOUT_MS = 3000L

    /** 候选顺序：发现端点最多 2 个；总候选最多 4 个。 */
    const val MAX_DISCOVERED_ENDPOINTS = 2
    const val MAX_CANDIDATES = 4

    // ---- 发现契约纯函数 ----

    /** 实例名：`Luma-<deviceId 前 8 位>`（deviceId 为完整 UUID 字符串，取前 8 个字符）。 */
    fun serviceName(deviceId: String): String =
        SERVICE_NAME_PREFIX + deviceId.trim().take(SERVICE_NAME_DEVICE_ID_LENGTH)

    /**
     * TXT 构造（顺序固定）：`txtvers=1`、`v=1`、`proto=1`、`id`、`role`。
     * 不包含端口（端口在 SRV），不包含任何密钥。
     */
    fun buildTxt(deviceId: String, role: String): Map<String, String> = linkedMapOf(
        "txtvers" to TXT_VERSION.toString(),
        "v" to "1",
        "proto" to "1",
        "id" to deviceId,
        "role" to role,
    )

    /** TXT → NSD 属性字节（`NsdServiceInfo.setAttribute(key, value)` 的 UTF-8 字节形态）。 */
    fun encodeTxt(deviceId: String, role: String): Map<String, ByteArray> =
        buildTxt(deviceId, role).mapValues { (_, value) -> value.toByteArray(Charsets.UTF_8) }

    /**
     * 把 `NsdServiceInfo.getAttributes()` 的原始字节解析为字符串表。
     * 容忍部分 ROM 返回的尾部 NUL；忽略空键；未知键原样保留（前向兼容）。
     * key 按 DNS-SD 规范大小写不敏感，统一转小写（与 Mac 端解析一致）。
     */
    fun parseTxt(raw: Map<String, ByteArray>): Map<String, String> {
        val parsed = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in raw) {
            val key = rawKey.trimEnd('\u0000').trim().lowercase()
            if (key.isEmpty()) continue
            val value = String(rawValue, Charsets.UTF_8).trimEnd('\u0000')
            parsed[key] = value
        }
        return parsed
    }

    /**
     * 判断一条 TXT 是否属于已配对的 Mac：
     * - `id` 必须严格等于 [pairedMacDeviceId]（身份只看 TXT，不看实例名）；
     * - `role` 缺省（或空）或为 `mac`；`role=android` / 其它值一律拒绝（大小写不敏感容错）。
     */
    fun matchesMac(attributes: Map<String, String>, pairedMacDeviceId: String): Boolean {
        if (pairedMacDeviceId.isBlank()) return false
        val id = attributes["id"]?.trim() ?: return false
        if (id != pairedMacDeviceId.trim()) return false
        val role = attributes["role"]?.trim()?.lowercase()
        return role.isNullOrEmpty() || role == ROLE_MAC
    }

    // ---- 地址过滤与排序 ----

    /**
     * 规范化并校验一个候选主机地址：
     * - 去空白与外层方括号；
     * - 跳过带 `%` 的 scoped IPv6（scope id 无法跨设备使用）与回环地址（127.0.0.0/8、::1）；
     * - 必须通过 [Pairing.isLocalHost]（RFC1918 / 链路本地 / CGNAT / IPv6 ULA）。
     *
     * 返回小写规范形（IPv6 十六进制大小写不敏感；`::ffff:a.b.c.d` 归一为 IPv4）；非法返回 null。
     */
    fun normalizeHost(raw: String): String? {
        var value = raw.trim()
        if (value.length >= 2 && value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length - 1)
        }
        // 残留方括号说明输入本身畸形（Pairing.isLocalHost 会宽松去掉首尾单边括号，这里必须拦住）。
        if (value.isEmpty() || value.contains('%') || value.contains('[') || value.contains(']')) {
            return null
        }
        if (value.startsWith("::ffff:", ignoreCase = true) && value.count { it == '.' } == 3) {
            value = value.substring("::ffff:".length)
        }
        val lower = value.lowercase()
        if (isLoopbackHost(lower)) return null
        if (!Pairing.isLocalHost(lower)) return null
        return lower
    }

    /**
     * 地址优先级：IPv4 非链路本地(0) < IPv6 ULA(1) < IPv4 链路本地(2) < IPv6 链路本地(3)。
     * 仅对已通过 [normalizeHost] 的地址调用。
     */
    internal fun hostRank(host: String): Int {
        val value = host.lowercase()
        return if (!value.contains(':')) {
            if (isIpv4LinkLocal(value)) 2 else 0
        } else {
            if (isIpv6LinkLocal(value)) 3 else 1
        }
    }

    /**
     * 从 NSD 返回的一组地址中挑选候选主机（已过滤、去重、排序）：
     * 优先 IPv4 非链路本地，其次 IPv6 ULA，再是链路本地；同档保持输入顺序。
     * 回环与 scoped IPv6 被跳过（含 `%` 的地址无法用于跨设备连接）。
     */
    fun selectHostAddresses(addresses: List<String>): List<String> {
        val seen = HashSet<String>()
        val ranked = ArrayList<Pair<Int, String>>()
        for (raw in addresses) {
            val host = normalizeHost(raw) ?: continue
            if (!seen.add(host)) continue
            ranked.add(hostRank(host) to host)
        }
        return ranked.sortedBy { it.first }.map { it.second }
    }

    /**
     * 把一条 NSD 服务记录转换成候选端点：先按 TXT 校验身份（`id == pairedMacDeviceId` 且
     * `role` 缺省或 `mac`），再校验端口与地址，最多取 2 个最优地址。
     */
    fun endpointsForService(
        attributes: Map<String, String>,
        port: Int,
        hostAddresses: List<String>,
        pairedMacDeviceId: String,
    ): List<LanEndpoint> {
        if (!matchesMac(attributes, pairedMacDeviceId)) return emptyList()
        if (port !in 1..65535) return emptyList()
        return selectHostAddresses(hostAddresses)
            .take(MAX_DISCOVERED_ENDPOINTS)
            .map { LanEndpoint(it, port) }
    }

    // ---- 候选回退链 ----

    /**
     * 生成最终候选顺序：发现（最多 2 个）→ 最近成功端点（last-known-good）→ 配对初始地址（seed）。
     *
     * - 每个候选都必须通过 [normalizeHost] 与端口校验（公网/回环/scoped IPv6/非法端口一律丢弃）；
     * - 按规范化后的 `host:port` 去重，保留首次出现的位置；
     * - 候选总数最多 [MAX_CANDIDATES]（4 个）；发现端点最多 [MAX_DISCOVERED_ENDPOINTS]（2 个）。
     */
    fun orderCandidates(
        discovered: List<LanEndpoint>,
        lastKnown: LanEndpoint?,
        seed: LanEndpoint?,
    ): List<LanEndpoint> {
        val result = ArrayList<LanEndpoint>(MAX_CANDIDATES)
        val seen = HashSet<String>()
        fun addIfValid(endpoint: LanEndpoint?): Boolean {
            if (endpoint == null || result.size >= MAX_CANDIDATES) return false
            val host = normalizeHost(endpoint.host) ?: return false
            if (endpoint.port !in 1..65535) return false
            if (!seen.add("$host:${endpoint.port}")) return false
            result.add(LanEndpoint(host, endpoint.port))
            return true
        }

        var discoveredCount = 0
        for (endpoint in discovered) {
            if (discoveredCount >= MAX_DISCOVERED_ENDPOINTS || result.size >= MAX_CANDIDATES) break
            if (addIfValid(endpoint)) discoveredCount++
        }
        if (result.size < MAX_CANDIDATES) addIfValid(lastKnown)
        if (result.size < MAX_CANDIDATES) addIfValid(seed)
        return result
    }

    /** HTTP 基础地址；IPv6 字面量按 URL 语法加方括号。 */
    fun httpBaseUrl(host: String, port: Int): String {
        val literal = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "http://$literal:$port"
    }

    // ---- 失败文案与异常（同步 / 配对 / 传输共用可操作提示） ----

    /**
     * 全部候选都网络失败时的可操作错误文案：
     * 同 Wi-Fi（非访客/AP 隔离）、Mac 同步已开启、关 VPN、Android 模拟器不支持 mDNS、
     * OEM 联网权限、macOS 本地网络权限。
     */
    fun allCandidatesFailedMessage(attempted: Int): String =
        "无法连接 Mac（已尝试 $attempted 个地址）。请确认手机与 Mac 在同一 Wi-Fi（非访客/AP 隔离网络）、" +
            "Mac 端已开启局域网同步、关闭 VPN；Android 模拟器不支持 mDNS 发现，请用真机；" +
            "并在系统设置里允许 Luma 的无线数据网络（部分 OPPO/一加/vivo 机型默认关闭未知来源应用的联网权限），" +
            "macOS 首次使用时请允许「本地网络」访问。"

    /** 没有任何可用候选地址（配对信息/配对码里的 host 非法或不在局域网）时的错误文案。 */
    fun noCandidateMessage(): String =
        "无法连接 Mac：没有可用的局域网地址，请重新扫码配对或检查配对文本。"

    /**
     * 是否应切换到下一个候选：只有网络错误（[SyncException.Network]）换地址；
     * 401 撤销 / 403 拒绝 / 协议不兼容 / 解密或响应错误一律不重试。
     */
    fun shouldRetryNextCandidate(error: SyncException): Boolean = error is SyncException.Network

    /** 全部候选网络失败：保留最后一次 IO 原因，消息换成可操作文案（logcat 仍可看到 cause）。 */
    internal fun allCandidatesFailed(
        attempted: Int,
        lastError: SyncException?,
    ): SyncException.Network = SyncException.Network(
        cause = lastError?.cause ?: IOException("all $attempted endpoint candidates failed"),
        message = allCandidatesFailedMessage(attempted),
    )

    /** 没有任何可用候选地址。 */
    internal fun noCandidateFailure(): SyncException.Network = SyncException.Network(
        cause = IOException("no usable endpoint candidate"),
        message = noCandidateMessage(),
    )

    // ---- 内部工具 ----

    private fun isLoopbackHost(host: String): Boolean {
        if (host == "::1") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts[0].toIntOrNull() == 127
    }

    private fun isIpv4LinkLocal(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts[0] == "169" && parts[1] == "254"
    }

    /** IPv6 链路本地：fe80::/10（首 16 位 hextet 落在 0xfe80..0xfebf）。 */
    private fun isIpv6LinkLocal(host: String): Boolean {
        val first = host.substringBefore(':').toIntOrNull(16) ?: return false
        return (first and 0xffc0) == 0xfe80
    }
}

/** 发现到的局域网端点（host 为不带方括号的地址字面量；URL 拼装用 [LanDiscovery.httpBaseUrl]）。 */
data class LanEndpoint(val host: String, val port: Int)

/** 局域网端点发现接口（真机为 NSD；单测注入 fake，便于验证回退顺序）。 */
interface LanEndpointDiscovery {
    /**
     * 发现指定 Mac 设备的候选端点（已过滤、排序，最多 2 个）。
     * 超时 / 失败返回空列表（或已发现部分），不应抛异常。
     */
    suspend fun discoverMac(macDeviceId: String): List<LanEndpoint>
}

/**
 * 发现式寻址解析器：发现 → 最近成功端点（last-known-good）→ 配对初始地址（seed）。
 *
 * - [discovery] 为 null 时等价于不做发现（只走回退链），便于单测与降级；
 * - 共享本实例的并发调用（同步 / 传输 / 配对可能同时触发）由 [discoveryMutex] 串行化：
 *   同一时刻只开一个 NSD 会话（API < 34 的旧栈 resolveService 只有单槽，并发会丢回调）；
 * - 另带很短的发现结果缓存（默认 [DEFAULT_CACHE_TTL_MS] = 1s）：把等待期间/紧随其后的
 *   重复发现合并成一次，避免第二次再等满 3s 超时；缓存只按 macDeviceId 命中且很快过期，
 *   不影响切换网络/更换 Mac 后重新发现。
 */
class LanEndpointResolver(
    private val discovery: LanEndpointDiscovery? = null,
    /** 发现结果短缓存时长（毫秒）；0 表示不缓存（主要供单测强制走真实发现）。 */
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
) {

    private val discoveryMutex = Mutex()
    private var cachedMacId: String? = null
    private var cachedAtNanos: Long = 0L
    private var cachedEndpoints: List<LanEndpoint> = emptyList()

    /**
     * 仅发现：异常/超时降级为空列表；结果再校验、去重、最多 2 个。
     * 并发调用串行执行；短时间内的同设备调用复用最近一次结果（含空结果，避免连续等超时）。
     */
    suspend fun discoverMac(macDeviceId: String): List<LanEndpoint> {
        if (macDeviceId.isBlank()) return emptyList()
        val source = discovery ?: return emptyList()
        return discoveryMutex.withLock {
            val now = System.nanoTime()
            if (cachedMacId == macDeviceId &&
                cacheTtlMs > 0 &&
                now - cachedAtNanos < cacheTtlMs * 1_000_000L
            ) {
                LanLog.i(
                    "复用 ${cacheTtlMs}ms 内的发现结果（mac=${macDeviceId.take(8)}，" +
                        "${cachedEndpoints.size} 个端点）"
                )
                return@withLock cachedEndpoints
            }
            val found = runCatching { source.discoverMac(macDeviceId) }.getOrElse { error ->
                LanLog.w("发现 Mac（mac=${macDeviceId.take(8)}）失败，改走最近成功/初始地址：${error.message}", error)
                emptyList()
            }
            val validated = LanDiscovery.orderCandidates(
                discovered = found,
                lastKnown = null,
                seed = null,
            )
            cachedMacId = macDeviceId
            cachedAtNanos = System.nanoTime()
            cachedEndpoints = validated
            validated
        }
    }

    /** 同步/传输前的候选顺序：发现 → 最近成功端点 → 配对初始地址（去重、校验、最多 4 个）。 */
    suspend fun candidates(
        macDeviceId: String,
        lastKnown: LanEndpoint?,
        seed: LanEndpoint?,
    ): List<LanEndpoint> {
        val discovered = discoverMac(macDeviceId)
        val ordered = LanDiscovery.orderCandidates(discovered, lastKnown, seed)
        LanLog.i(
            "Mac 候选端点（mac=${macDeviceId.take(8)}）：" +
                ordered.joinToString { "${it.host}:${it.port}" }.ifEmpty { "无" }
        )
        return ordered
    }

    /** 已配对信息对应的候选顺序（发现 → last-known-good → seed）。 */
    suspend fun candidatesFor(paired: SyncSettingsStore.PairedInfo): List<LanEndpoint> =
        candidates(paired.macDeviceId, paired.lastKnownEndpoint(), paired.seedEndpoint())

    /** 配对阶段的候选顺序：按 invite.macDeviceId 发现 → invite 里的初始地址。 */
    suspend fun pairingCandidates(invite: Pairing.Invite): List<LanEndpoint> =
        candidates(
            macDeviceId = invite.macDeviceId,
            lastKnown = null,
            seed = LanEndpoint(invite.host, invite.port),
        )

    companion object {
        /**
         * 发现结果短缓存：只合并短时间内的重复发现（避免第二次再等满 3s 超时），
         * 同时保证切网/换 Mac 后 1s 内即可重新发现，不会长期使用旧结果。
         */
        const val DEFAULT_CACHE_TTL_MS = 1000L
    }
}

/**
 * 配对阶段候选解析（独立函数便于单测）：有 resolver 时先按 invite.macDeviceId 发现，
 * 无 resolver（单测/旧接线）时退化为仅 invite 初始地址。
 */
suspend fun resolvePairingCandidates(
    invite: Pairing.Invite,
    endpointResolver: LanEndpointResolver?,
): List<LanEndpoint> = endpointResolver?.pairingCandidates(invite)
    ?: LanDiscovery.orderCandidates(
        discovered = emptyList(),
        lastKnown = null,
        seed = LanEndpoint(invite.host, invite.port),
    )

/** 已配对信息里的最近成功端点（last-known-good）。 */
fun SyncSettingsStore.PairedInfo.lastKnownEndpoint(): LanEndpoint = LanEndpoint(host, port)

/** 已配对信息里的配对初始地址（二维码/手动文本原始地址，回退用）。 */
fun SyncSettingsStore.PairedInfo.seedEndpoint(): LanEndpoint = LanEndpoint(seedHost, seedPort)

/**
 * 统一日志出口（tag: `LumaSync`）。
 *
 * 真机正常写入 logcat；JVM 单测里 `android.util.Log` 是未 mock 的桩（调用会抛异常），
 * 这里用 runCatching 静默降级，保证纯逻辑单测不受日志调用影响（日志本身不影响逻辑）。
 */
internal object LanLog {
    private const val TAG = "LumaSync"

    fun i(message: String) {
        runCatching { android.util.Log.i(TAG, message) }
    }

    fun w(message: String, error: Throwable? = null) {
        runCatching {
            if (error != null) {
                android.util.Log.w(TAG, message, error)
            } else {
                android.util.Log.w(TAG, message)
            }
        }
    }
}
