package app.luma.android.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper

/**
 * Android 侧 NSD 广告：传输服务监听成功后广播 `_luma._tcp` 服务，供 Mac 端发现。
 *
 * 契约（docs/sync-protocol.md §1）：
 * - 类型 `_luma._tcp`；实例名 `Luma-<deviceId 前 8 位>`；
 * - TXT：`txtvers=1`、`v=1`、`proto=1`、`id=<myDeviceId>`、`role=android`；
 *   端口由 SRV 携带（`NsdServiceInfo.port` 即传输服务监听端口），TXT 不含密钥；
 * - 仅已配对时由 [app.luma.android.feature.transfer.TransferServer] 在 `start()` 成功后调用
 *   [start]，`stop()` 时调用 [stop]；解除配对/401 清配对会经 `SyncSettingsStore.onPairingCleared`
 *   停止传输服务，从而注销广告。
 *
 * 线程模型：所有状态只在主线程读写；[start]/[stop] 可从任意线程调用（非主线程投递到主线程）。
 * NSD 注册/注销回调也统一投递到主线程串行处理，避免注册与注销竞态。
 * 广告失败只记日志、不抛出，不影响本地传输服务与 Mac 经同步缓存/同步信封的传输路径。
 */
class LanServiceAdvertiser(
    context: Context,
    private val deviceIdProvider: () -> String,
) {

    private val appContext: Context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    // ---- 以下状态仅在主线程访问 ----
    private var desiredPort: Int? = null
    private var activeListener: NsdManager.RegistrationListener? = null
    private var requestedPort: Int = 0
    private var registered: Boolean = false
    private var unregistering: Boolean = false

    /** 当前已成功注册的端口（0=未广告）；跨线程只读快照，用于日志与排查。 */
    @Volatile
    private var advertisedPort: Int = 0

    val isAdvertised: Boolean get() = advertisedPort != 0

    /**
     * 请求广告 `port`（幂等；端口变化会先注销旧广告再重新注册）。
     * 端口非法返回 false；NSD 不可用/注册失败只记日志并返回 true（调用方不依赖广告成功）。
     *
     * 注意：[desiredPort] 与其余状态一样只在主线程写；非主线程调用时把「写目标 + 推进状态机」
     * 整体投递到主线程，避免跨线程写读竞态（例如主线程正在 reconcile 时被外部改掉目标端口）。
     */
    fun start(port: Int): Boolean {
        if (port !in 1..65535) {
            LanLog.w("NSD 广告端口非法：$port")
            return false
        }
        runOnMain {
            desiredPort = port
            reconcile()
        }
        return true
    }

    /** 停止广告（幂等）：已注册则注销；注册进行中则等注册回调后立即注销。 */
    fun stop() {
        runOnMain {
            desiredPort = null
            reconcile()
        }
    }

    /**
     * 主线程串行执行：状态机与 NsdManager 回调处理都在这里跑。
     * 兜底捕获 Exception 只记日志——主线程/回调线程上的未捕获异常会直接崩进程，而广告失败
     * 不应影响本地传输服务；状态机内部已对各 NSD 调用单独 try/catch，这里是最后一道保险。
     */
    private fun runOnMain(block: () -> Unit) {
        val guarded: () -> Unit = {
            try {
                block()
            } catch (e: Exception) {
                LanLog.w("NSD 广告状态机异常（不影响传输服务）", e)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            guarded()
        } else {
            handler.post(guarded)
        }
    }

    /** 状态机推进：让真实注册状态向 [desiredPort] 收敛（只在主线程调用）。 */
    private fun reconcile() {
        val want = desiredPort
        val listener = activeListener

        if (want == null) {
            // 期望停止：已注册则注销；注册中则等 onServiceRegistered 后由回调再次 reconcile 注销。
            if (listener != null && registered && !unregistering) {
                requestUnregister(listener)
            }
            return
        }

        if (listener == null) {
            register(want)
            return
        }

        if (registered && !unregistering) {
            if (requestedPort == want) return // 已在广告目标端口
            requestUnregister(listener) // 端口变化：先注销，回调后再注册新端口
            return
        }
        // 其余情况：注册中（等 onServiceRegistered / onRegistrationFailed）或注销中（等回调）。
    }

    private fun register(port: Int) {
        val nsd = appContext.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            LanLog.w("NSD 服务不可用，跳过广告（不影响传输）")
            return
        }
        val deviceId = runCatching { deviceIdProvider() }.getOrElse { error ->
            LanLog.w("读取本机 deviceId 失败，跳过 NSD 广告", error)
            return
        }
        if (deviceId.isBlank()) {
            LanLog.w("本机 deviceId 为空，跳过 NSD 广告")
            return
        }
        val serviceName = LanDiscovery.serviceName(deviceId)
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = LanDiscovery.SERVICE_TYPE
            this.port = port
            LanDiscovery.buildTxt(deviceId, LanDiscovery.ROLE_ANDROID).forEach { (key, value) ->
                setAttribute(key, value)
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                runOnMain {
                    if (activeListener !== this) return@runOnMain
                    LanLog.w("NSD 广告注册失败：$serviceName port=$port error=$errorCode（不影响传输）")
                    resetActive()
                    // 注册期间目标端口已变化时才立即重试；同一端口失败不自动重试，避免死循环。
                    val next = desiredPort
                    if (next != null && next != port) reconcile()
                }
            }

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                runOnMain {
                    if (activeListener !== this) return@runOnMain
                    registered = true
                    unregistering = false
                    requestedPort = port
                    advertisedPort = port
                    LanLog.i(
                        "NSD 广告已注册：${serviceInfo.serviceName}（${LanDiscovery.SERVICE_TYPE}）" +
                            " port=$port id=${deviceId.take(8)}…"
                    )
                    reconcile()
                }
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                runOnMain {
                    if (activeListener !== this) return@runOnMain
                    LanLog.w("NSD 广告注销失败：$serviceName error=$errorCode")
                    resetActive()
                    reconcile()
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                runOnMain {
                    if (activeListener !== this) return@runOnMain
                    LanLog.i("NSD 广告已注销：${serviceInfo.serviceName}")
                    resetActive()
                    reconcile()
                }
            }
        }
        activeListener = listener
        requestedPort = port
        registered = false
        unregistering = false
        advertisedPort = 0
        try {
            nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            LanLog.i("NSD 广告注册请求：$serviceName port=$port")
        } catch (e: Exception) {
            LanLog.w("NSD 广告注册异常：$serviceName port=$port（不影响传输）", e)
            resetActive()
        }
    }

    private fun requestUnregister(listener: NsdManager.RegistrationListener) {
        val nsd = appContext.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            resetActive()
            return
        }
        unregistering = true
        advertisedPort = 0
        try {
            nsd.unregisterService(listener)
        } catch (e: Exception) {
            LanLog.w("NSD 广告注销异常", e)
            resetActive()
            reconcile()
        }
    }

    private fun resetActive() {
        activeListener = null
        requestedPort = 0
        registered = false
        unregistering = false
        advertisedPort = 0
    }
}
