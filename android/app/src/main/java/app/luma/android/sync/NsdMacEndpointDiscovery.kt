package app.luma.android.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

/**
 * Android NSD 发现已配对 Mac（`_luma._tcp`）：
 *
 * - API 34+：`discoverServices(String, int, DiscoveryListener)`，对 `onServiceFound` 的
 *   `NsdServiceInfo` 调 `registerServiceInfoCallback(NsdServiceInfo, Executor, ServiceInfoCallback)`，
 *   在 `onServiceUpdated` 里读取 `hostAddresses` / `port` / `attributes`。
 *   （compileSdk 36 没有 `registerServiceInfoCallback(DiscoveryRequest, ...)`，那是 API 35+ flagged，
 *   不要使用；这里用 `NsdServiceInfo` 版。）
 *   **回调 Executor 必须使用不会结束的 `appContext.mainExecutor`，不能用会 shutdown 的私有线程池**：
 *   NsdManager 的 ServiceHandler 在发现超时/注销后仍可能向该 Executor 投递迟到回调
 *   （onServiceUpdated / onServiceLost / onServiceInfoCallbackUnregistered 等）；若 Executor 已终止，
 *   `executor.execute` 会在其 ConnectivityThread 上抛 `RejectedExecutionException`（无人捕获）→ 进程崩溃。
 * - API 26–33：`discoverServices` + 串行 `resolveService` 队列（并发 resolve 在部分 ROM 上会丢回调）；
 *   解析后取 `@Suppress("DEPRECATION") host` 与 attributes；短暂持有
 *   `WifiManager.MulticastLock`（`setReferenceCounted(false)`，finally release，SecurityException 容错）。
 *
 * 身份校验只看 TXT：`id == paired.macDeviceId` 且 `role` 缺省或 `mac`；地址过滤/排序见 [LanDiscovery]。
 * 单次发现预算 [timeoutMs]（默认 3s）：匹配到 Mac 后立即返回（最多 2 个端点），
 * 超时 / 失败返回已发现部分（通常为空），由上层回退 last-known-good 与 seed。
 *
 * 所有 NSD 回调都用 [guardNsdCallback] 兜底：回调运行在 NsdManager 的 ConnectivityThread（发现/解析）
 * 或主线程（ServiceInfoCallback），任何未捕获异常都会导致进程崩溃；异常只记日志并按超时/回退处理。
 *
 * 注意：Android 模拟器不支持 mDNS（NSD），真机验证才能看到发现效果。
 */
class NsdMacEndpointDiscovery(
    context: Context,
    private val timeoutMs: Long = LanDiscovery.DISCOVERY_TIMEOUT_MS,
) : LanEndpointDiscovery {

    private val appContext: Context = context.applicationContext

    override suspend fun discoverMac(macDeviceId: String): List<LanEndpoint> =
        withContext(Dispatchers.IO) {
            if (macDeviceId.isBlank()) return@withContext emptyList()
            val nsd = appContext.getSystemService(NsdManager::class.java)
            if (nsd == null) {
                LanLog.w("NSD 服务不可用，跳过发现")
                return@withContext emptyList()
            }
            // API < 34 的旧 NSD 栈需要组播锁才能稳定收到 mDNS 响应；API 34+ 平台 mDNS 不需要。
            val multicastLock = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                acquireMulticastLock()
            } else {
                null
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // 回调 Executor 用 mainExecutor（API 28+；本分支仅 API 34+ 进入，安全）：
                    // 它是常驻、不会 terminate 的 Executor，注销后 NsdManager 再投递迟到回调也不会
                    // 抛 RejectedExecutionException。严禁换成 finally 里 shutdownNow 的私有线程池。
                    ServiceInfoCallbackDiscovery(
                        nsd = nsd,
                        callbackExecutor = appContext.mainExecutor,
                        timeoutMs = timeoutMs,
                    ).discover(macDeviceId)
                } else {
                    SerialResolveDiscovery(nsd, timeoutMs).discover(macDeviceId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                LanLog.w("NSD 发现被系统拒绝（检查局域网/组播权限与系统限制）", e)
                emptyList()
            } catch (e: Exception) {
                LanLog.w("NSD 发现异常", e)
                emptyList()
            } finally {
                releaseMulticastLock(multicastLock)
            }
        }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? = try {
        val wifi = appContext.getSystemService(WifiManager::class.java)
        if (wifi == null) {
            LanLog.w("WifiManager 不可用，无法持有 MulticastLock（继续尝试 NSD）")
            null
        } else {
            wifi.createMulticastLock(MULTICAST_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    } catch (e: SecurityException) {
        LanLog.w("MulticastLock 获取被拒绝（缺少 CHANGE_WIFI_MULTICAST_STATE？）", e)
        null
    } catch (e: Exception) {
        LanLog.w("MulticastLock 获取异常（继续尝试 NSD）", e)
        null
    }

    private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
        if (lock == null) return
        runCatching { if (lock.isHeld) lock.release() }
            .onFailure { LanLog.w("MulticastLock 释放失败", it) }
    }

    private companion object {
        const val MULTICAST_LOCK_TAG = "luma-nsd"
    }
}

/**
 * NSD 回调统一兜底：DiscoveryListener / ResolveListener 可能运行在 NsdManager 的
 * ConnectivityThread，ServiceInfoCallback 运行在主线程；任何未捕获异常都可能导致进程崩溃。
 * 这里捕获 Exception 并只记日志，由超时 / 回退链继续处理（不改变发现结果语义）。
 */
private inline fun guardNsdCallback(label: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        LanLog.w("NSD 回调异常（$label）", e)
    }
}

/**
 * API 34+ 发现路径：`discoverServices` + `registerServiceInfoCallback`。
 * 仅在 `Build.VERSION.SDK_INT >= 34` 分支实例化，避免旧系统加载 API 34 才有的类型。
 *
 * [callbackExecutor] 必须是不会结束的 Executor（调用方传 `appContext.mainExecutor`）：
 * NsdManager 在超时/注销后仍可能向它投递迟到回调（onServiceUpdated / onServiceLost /
 * onServiceInfoCallbackUnregistered 等），若使用已 shutdown 的私有线程池，会在其
 * ConnectivityThread 上触发 `RejectedExecutionException` 并崩溃；mainExecutor 永不 terminate。
 * 回调改在主线程后只做轻量解析/complete；`closed` 代际标记 + 锁保证迟到回调被安全忽略。
 */
private class ServiceInfoCallbackDiscovery(
    private val nsd: NsdManager,
    private val callbackExecutor: Executor,
    private val timeoutMs: Long,
) {

    private val lock = Any()
    private val endpoints = LinkedHashSet<LanEndpoint>()
    private val callbacks = ArrayList<NsdManager.ServiceInfoCallback>()
    private val seenServices = HashSet<String>()

    /** 只在 [lock] 内写；回调线程读取用于快速退出，标 @Volatile 保证可见性。 */
    @Volatile
    private var closed = false

    suspend fun discover(macDeviceId: String): List<LanEndpoint> {
        val result = CompletableDeferred<List<LanEndpoint>>()

        fun addEndpoints(found: List<LanEndpoint>) {
            if (found.isEmpty()) return
            val snapshot: List<LanEndpoint>? = synchronized(lock) {
                if (!closed) {
                    for (endpoint in found) {
                        if (endpoints.size >= LanDiscovery.MAX_DISCOVERED_ENDPOINTS) break
                        endpoints.add(endpoint)
                    }
                }
                if (endpoints.isNotEmpty()) endpoints.toList() else null
            }
            if (snapshot != null) result.complete(snapshot)
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                guardNsdCallback("onDiscoveryStarted") { LanLog.i("NSD 开始发现：$serviceType") }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                guardNsdCallback("onStartDiscoveryFailed") {
                    LanLog.w("NSD 启动发现失败：$serviceType error=$errorCode")
                    result.complete(emptyList())
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                guardNsdCallback("onStopDiscoveryFailed") {
                    LanLog.w("NSD 停止发现失败：$serviceType error=$errorCode")
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                guardNsdCallback("onDiscoveryStopped") { LanLog.i("NSD 发现已停止：$serviceType") }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                guardNsdCallback("onServiceFound") {
                    val key = "${serviceInfo.serviceName}|${serviceInfo.serviceType}"
                    val shouldRegister = synchronized(lock) {
                        if (closed) return@synchronized false
                        // 同一服务可能被重复上报；重复 registerServiceInfoCallback 会被拒绝。
                        seenServices.add(key)
                    }
                    if (!shouldRegister) return@guardNsdCallback
                    LanLog.i("NSD 发现服务：${serviceInfo.serviceName}（${serviceInfo.serviceType}）")

                    val callback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            guardNsdCallback("onServiceInfoCallbackRegistrationFailed") {
                                LanLog.w("NSD 监听服务信息失败：${serviceInfo.serviceName} error=$errorCode")
                            }
                        }

                        override fun onServiceUpdated(updated: NsdServiceInfo) {
                            guardNsdCallback("onServiceUpdated") {
                                if (closed) return@guardNsdCallback
                                // API 34+ 首选 hostAddresses（可能含 IPv4+IPv6）；个别 ROM 为空时退回 host。
                                @Suppress("DEPRECATION")
                                val legacyHost = updated.host?.hostAddress
                                val hosts = updated.hostAddresses.mapNotNull { it?.hostAddress }
                                    .ifEmpty { listOfNotNull(legacyHost) }
                                val txt = LanDiscovery.parseTxt(updated.attributes)
                                val found = LanDiscovery.endpointsForService(
                                    attributes = txt,
                                    port = updated.port,
                                    hostAddresses = hosts,
                                    pairedMacDeviceId = macDeviceId,
                                )
                                if (found.isNotEmpty()) {
                                    LanLog.i(
                                        "NSD 匹配到已配对 Mac：${updated.serviceName} → " +
                                            found.joinToString { "${it.host}:${it.port}" }
                                    )
                                    addEndpoints(found)
                                } else if (txt["id"] == macDeviceId) {
                                    LanLog.w(
                                        "NSD 命中目标 id 但地址/端口不可用：${updated.serviceName} " +
                                            "hosts=$hosts port=${updated.port}"
                                    )
                                } else {
                                    LanLog.i(
                                        "NSD 忽略非目标服务：${updated.serviceName} " +
                                            "id=${txt["id"]} role=${txt["role"]}"
                                    )
                                }
                            }
                        }

                        override fun onServiceLost() {
                            guardNsdCallback("onServiceLost") {
                                LanLog.i("NSD 服务消失：${serviceInfo.serviceName}")
                            }
                        }

                        override fun onServiceInfoCallbackUnregistered() {
                            guardNsdCallback("onServiceInfoCallbackUnregistered") {
                                LanLog.i("NSD 服务监听已注销：${serviceInfo.serviceName}")
                            }
                        }
                    }

                    val tracked = synchronized(lock) {
                        if (closed) {
                            false
                        } else {
                            callbacks.add(callback)
                            true
                        }
                    }
                    if (!tracked) return@guardNsdCallback
                    try {
                        // 注意：这里传的是不会 terminate 的 callbackExecutor（mainExecutor），
                        // 绝不能传已/将被 shutdown 的私有线程池（见类注释）。
                        nsd.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
                    } catch (e: Exception) {
                        LanLog.w("NSD registerServiceInfoCallback 异常：${serviceInfo.serviceName}", e)
                    }
                    // 与 cleanup 竞态兜底：若注册期间已关闭（cleanup 快照早于 add），立即反注册，避免回调泄漏。
                    val stillWanted = synchronized(lock) { !closed }
                    if (!stillWanted) {
                        runCatching { nsd.unregisterServiceInfoCallback(callback) }
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                guardNsdCallback("onServiceLost") {
                    LanLog.i("NSD 服务消失：${serviceInfo.serviceName}")
                }
            }
        }

        try {
            nsd.discoverServices(LanDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            val found = withTimeoutOrNull(timeoutMs) { result.await() }
                ?: synchronized(lock) { endpoints.toList() }
            if (found.isEmpty()) {
                LanLog.i("NSD 发现超时/无匹配 Mac（mac=${macDeviceId.take(8)}），回退最近成功/初始地址")
            }
            return found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LanLog.w("NSD 发现异常", e)
            return emptyList()
        } finally {
            val toUnregister = synchronized(lock) {
                closed = true
                callbacks.toList()
            }
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                .onFailure { LanLog.w("NSD stopServiceDiscovery 失败", it) }
            for (callback in toUnregister) {
                // 注册失败的回调已被系统移除，unregister 会抛 IllegalArgumentException，忽略即可。
                runCatching { nsd.unregisterServiceInfoCallback(callback) }
            }
            // 不关闭/不 terminate 任何 Executor：回调 Executor 是 mainExecutor（常驻）。
            // NsdManager 在注销后仍可能向它投递迟到回调（onServiceUpdated/onServiceLost/
            // onServiceInfoCallbackUnregistered）；closed 标记让这些迟到回调安全忽略。
            if (!result.isCompleted) result.cancel()
        }
    }
}

/**
 * API 26–33 发现路径：`discoverServices` + 串行 `resolveService` 队列。
 * 仅在 `Build.VERSION.SDK_INT < 34` 分支实例化；旧 NSD 栈并发 resolve 会丢回调，这里保证同一时刻只有一个解析。
 * 本路径不使用任何自建 Executor（旧 NsdManager 直接在内部线程回调），不存在线程池被关闭后仍被投递的问题。
 */
private class SerialResolveDiscovery(
    private val nsd: NsdManager,
    private val timeoutMs: Long,
) {

    private val lock = Any()
    private val endpoints = LinkedHashSet<LanEndpoint>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val seenServices = HashSet<String>()
    private var resolving = false
    private var done = false

    /** 只在 [lock] 内写；回调线程读取用于快速退出。 */
    @Volatile
    private var closed = false

    suspend fun discover(macDeviceId: String): List<LanEndpoint> {
        val result = CompletableDeferred<List<LanEndpoint>>()

        fun handleResolved(info: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            val host = info.host?.hostAddress
            val txt = LanDiscovery.parseTxt(info.attributes)
            val found = LanDiscovery.endpointsForService(
                attributes = txt,
                port = info.port,
                hostAddresses = listOfNotNull(host),
                pairedMacDeviceId = macDeviceId,
            )
            if (found.isEmpty()) {
                if (txt["id"] == macDeviceId) {
                    LanLog.w(
                        "NSD 命中目标 id 但地址/端口不可用：${info.serviceName} " +
                            "host=$host port=${info.port}"
                    )
                }
                return
            }
            LanLog.i(
                "NSD 解析到已配对 Mac：${info.serviceName} → " +
                    found.joinToString { "${it.host}:${it.port}" }
            )
            val snapshot: List<LanEndpoint>? = synchronized(lock) {
                if (closed || done) return@synchronized null
                for (endpoint in found) {
                    if (endpoints.size >= LanDiscovery.MAX_DISCOVERED_ENDPOINTS) break
                    endpoints.add(endpoint)
                }
                if (endpoints.isNotEmpty()) {
                    done = true
                    endpoints.toList()
                } else {
                    null
                }
            }
            if (snapshot != null) result.complete(snapshot)
        }

        // 串行解析泵：同一时刻最多一个 resolve 在途；回调结束后推进队列。
        fun pump() {
            while (true) {
                val next = synchronized(lock) {
                    if (closed || done || resolving) return@synchronized null
                    val item = queue.removeFirstOrNull() ?: return@synchronized null
                    resolving = true
                    item
                } ?: return
                val resolveListener = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        guardNsdCallback("onResolveFailed") {
                            LanLog.w("NSD 解析失败：${serviceInfo.serviceName} error=$errorCode")
                        }
                        synchronized(lock) { resolving = false }
                        guardNsdCallback("onResolveFailed.pump") { pump() }
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        // 解析回调异常不能外泄到 NsdManager 内部线程；无论如何都复位 resolving 并推进队列。
                        guardNsdCallback("onServiceResolved") {
                            try {
                                handleResolved(serviceInfo)
                            } finally {
                                synchronized(lock) { resolving = false }
                            }
                        }
                        guardNsdCallback("onServiceResolved.pump") { pump() }
                    }
                }
                try {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(next, resolveListener)
                    return // 等回调；下一个由回调里的 pump 发起
                } catch (e: Exception) {
                    LanLog.w("NSD resolveService 调用异常：${next.serviceName}", e)
                    synchronized(lock) { resolving = false }
                    // 继续尝试队列里的下一个
                }
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                guardNsdCallback("onDiscoveryStarted") { LanLog.i("NSD 开始发现：$serviceType") }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                guardNsdCallback("onStartDiscoveryFailed") {
                    LanLog.w("NSD 启动发现失败：$serviceType error=$errorCode")
                    synchronized(lock) { done = true }
                    result.complete(emptyList())
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                guardNsdCallback("onStopDiscoveryFailed") {
                    LanLog.w("NSD 停止发现失败：$serviceType error=$errorCode")
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                guardNsdCallback("onDiscoveryStopped") { LanLog.i("NSD 发现已停止：$serviceType") }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                guardNsdCallback("onServiceFound") {
                    val key = "${serviceInfo.serviceName}|${serviceInfo.serviceType}"
                    val enqueued = synchronized(lock) {
                        if (closed || done) return@synchronized false
                        if (!seenServices.add(key)) return@synchronized false
                        queue.addLast(serviceInfo)
                        true
                    }
                    if (enqueued) {
                        LanLog.i("NSD 发现服务：${serviceInfo.serviceName}（${serviceInfo.serviceType}）")
                        pump()
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                guardNsdCallback("onServiceLost") {
                    LanLog.i("NSD 服务消失：${serviceInfo.serviceName}")
                }
            }
        }

        try {
            nsd.discoverServices(LanDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            val found = withTimeoutOrNull(timeoutMs) { result.await() }
                ?: synchronized(lock) { endpoints.toList() }
            if (found.isEmpty()) {
                LanLog.i("NSD 发现超时/无匹配 Mac（mac=${macDeviceId.take(8)}），回退最近成功/初始地址")
            }
            return found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LanLog.w("NSD 发现异常", e)
            return emptyList()
        } finally {
            synchronized(lock) {
                closed = true
                done = true
                queue.clear()
            }
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                .onFailure { LanLog.w("NSD stopServiceDiscovery 失败", it) }
            if (!result.isCompleted) result.cancel()
        }
    }
}
