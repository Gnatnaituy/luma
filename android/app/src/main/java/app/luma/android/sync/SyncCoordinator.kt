package app.luma.android.sync

import android.content.Context
import app.luma.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 同步状态（契约 §3.7）：设置页与 UI 观察用。 */
sealed interface SyncState {
    data object Idle : SyncState
    data object Running : SyncState
    data class Ok(val at: Double) : SyncState
    data class Error(val reason: String) : SyncState
    data object Unpaired : SyncState
}

/** syncOnce 的返回值。 */
sealed interface SyncResult {
    data object Unpaired : SyncResult
    data class Success(val at: Double) : SyncResult
    data class Failure(val reason: String) : SyncResult
}

/**
 * 同步协调器（契约 §3.7）。
 *
 * - 启动时给所有店注入 onMutation 回调，维护写戳 meta；
 * - buildEnvelope：eligibleForEnvelope 过滤；无 meta 的记录按协议 §5
 *   引导规则取 payload.createdAt，否则取当前时刻，deviceId 取当前设备；
 * - applyMerged：twofactor.secrets 受本地开关控制（关闭则忽略该 dataset，
 *   不删除本地密钥）；缺席 dataset 不动；墓碑写回 meta；随后做 30 天墓碑清理；
 * - syncOnce：每次解析候选（发现 → last-known-good → seed），仅对网络错误换候选；
 *   401 清配对（触发 onPairingCleared）并返回 Unpaired；BadResponse/Crypto/UnsupportedProtocol
 *   不换地址；成功后把所用端点写回 last-known-good；全部网络失败给出可操作文案；
 * - syncOnce 用 Mutex 串行化并与在途请求合并，避免 ON_START 与自动循环重叠重复请求。
 */
class SyncCoordinator(
    context: Context,
    private val stores: List<SyncableStore>,
    private val settings: SyncSettingsStore,
    /** 传输服务端口提供者（docs/transfer-protocol.md §1）：监听中返回端口，否则 null。 */
    private val transferPortProvider: (() -> Int?)? = null,
    /** 发现式寻址解析器（发现 → 最近成功 → 配对初始地址）；null 时只用缓存/初始地址回退。 */
    private val endpointResolver: LanEndpointResolver? = null,
) {

    private val meta = SyncMetaStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storesByKey: Map<String, SyncableStore> = stores.associateBy { it.datasetKey }
    private var autoJob: Job? = null
    private val syncMutex = Mutex()

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    init {
        // 契约 §3.6：启动时给所有店注入写戳回调。
        for (store in stores) {
            store.onMutation = { datasetKey, changed, removed ->
                handleMutation(datasetKey, changed, removed)
            }
        }
    }

    /**
     * 店的增/删/改回调：为变更 id 盖当前设备写戳；无 meta 的记录按协议 §5
     * 引导（updatedAt 取 payload.createdAt，否则取当前时刻）。
     */
    private fun handleMutation(datasetKey: String, changed: Set<String>, removed: Set<String>) {
        val store = storesByKey[datasetKey] ?: return
        val now = System.currentTimeMillis() / 1000.0
        for (id in changed) {
            val metaValue = meta.get(datasetKey, id)
            val stamped =
                if (metaValue == null) bootstrapMeta(store, id, now)
                else RecordMeta(settings.myDeviceId, now)
            meta.put(datasetKey, id, stamped)
        }
        for (id in removed) {
            meta.put(datasetKey, id, RecordMeta(settings.myDeviceId, now, deletedAt = now))
        }
    }

    /** 协议 §5 引导规则：updatedAt 取 payload.createdAt（有此字段者），否则取 now。 */
    private fun bootstrapMeta(store: SyncableStore, id: String, now: Double): RecordMeta {
        val payload = store.buildRecord(id, RecordMeta(settings.myDeviceId, now), isTombstone = false).payload
        val createdAt = payload["createdAt"]?.jsonPrimitive?.doubleOrNull
        return RecordMeta(settings.myDeviceId, createdAt ?: now)
    }

    /**
     * 构建发起方全量状态信封（协议 §4）。
     *
     * - 头部：deviceId = 安装时生成 UUID（存 settings）；deviceName = Build.MODEL；
     * - 每个 eligible 店一个 dataset：存活记录 + 保留期内的墓碑；
     * - 无 meta 的记录当场引导并把引导结果写回 meta（保证下次构建稳定）。
     */
    fun buildEnvelope(nowSeconds: Double): SyncEnvelope {
        val datasets = LinkedHashMap<String, SyncDataset>()
        for (store in stores) {
            if (!store.eligibleForEnvelope()) continue
            val datasetKey = store.datasetKey
            val liveIds = store.liveIds()
            val tombstoneIds = meta.tombstoneIds(datasetKey)
            val records = (liveIds + tombstoneIds).map { id ->
                val recordMeta = meta.get(datasetKey, id) ?: bootstrapMeta(store, id, nowSeconds).also {
                    meta.put(datasetKey, id, it)
                }
                store.buildRecord(id, recordMeta, isTombstone = id !in liveIds)
            }.sortedBy { it.id }
            datasets[datasetKey] = SyncDataset(records)
        }
        return SyncEnvelope(
            deviceId = settings.myDeviceId,
            deviceName = settings.deviceName,
            appVersion = BuildConfig.VERSION_NAME,
            syncedAt = nowSeconds,
            transferPort = transferPortProvider?.invoke(),
            datasets = datasets,
        )
    }

    /**
     * 应用合并结果：
     * - 缺席 dataset 不动（协议 §4）；
     * - twofactor.secrets 只有本地开关打开才应用（关闭时静默忽略，协议 §5）；
     * - 存活记录全集传给店的 applyRecords（墓碑不传入）；
     * - 合并结果（含墓碑）对齐 meta，随后按 30 天清理过期墓碑（协议 §6）。
     */
    fun applyMerged(envelope: SyncEnvelope, nowSeconds: Double) {
        for (store in stores) {
            val datasetKey = store.datasetKey
            val dataset = envelope.datasets[datasetKey] ?: continue
            // 各店自己决定是否接收（twofactor.secrets 的开关在店内部过滤，协议 §5）。
            store.applyRecords(dataset.records.filter { it.deletedAt == null })
            meta.applyDataset(datasetKey, dataset.records)
        }
        meta.purgeExpiredTombstones(nowSeconds)
    }

    /**
     * 前台触发入口：完整跑 build → POST → merge → apply。
     *
     * - 未配对时直接返回 Unpaired；401 清空配对信息（触发 onPairingCleared）并置 Unpaired（协议 §8）；
     * - 候选顺序：发现 → last-known-good → seed；仅 [SyncException.Network] 换候选；
     *   BadResponse / Crypto / UnsupportedProtocol 不换地址；
     * - 成功（鉴权、解密、合并均通过）后把所用端点写回 settings 的 last-known-good；
     * - 并发保护：若已有 syncOnce 在途（ON_START 与自动循环重叠），等待其结束并复用结果，不重复发请求。
     */
    suspend fun syncOnce(): SyncResult {
        if (syncMutex.tryLock()) {
            try {
                return runSyncLocked()
            } finally {
                syncMutex.unlock()
            }
        }
        // 已有同步在途：等待其结束并复用终态（不重复请求）。
        // 若上一次被取消（状态回到 Idle）或未留下终态，则由本次调用补跑一次，避免 ON_START/自动循环
        // 互相取消后出现「谁都没同步」的空窗。
        return syncMutex.withLock {
            when (val state = _state.value) {
                is SyncState.Ok -> SyncResult.Success(state.at)
                is SyncState.Error -> SyncResult.Failure(state.reason)
                SyncState.Unpaired -> SyncResult.Unpaired
                SyncState.Idle, SyncState.Running -> runSyncLocked()
            }
        }
    }

    /** 持锁执行一次同步（调用方保证持有 [syncMutex]）。 */
    private suspend fun runSyncLocked(): SyncResult {
        val pairing = settings.paired ?: run {
            _state.value = SyncState.Unpaired
            return SyncResult.Unpaired
        }
        _state.value = SyncState.Running
        return try {
            val now = System.currentTimeMillis() / 1000.0
            val request = buildEnvelope(now)
            val candidates = endpointResolver?.candidatesFor(pairing)
                ?: LanDiscovery.orderCandidates(
                    discovered = emptyList(),
                    lastKnown = pairing.lastKnownEndpoint(),
                    seed = pairing.seedEndpoint(),
                )
            if (candidates.isEmpty()) throw LanDiscovery.noCandidateFailure()

            var response: SyncEnvelope? = null
            var confirmed: LanEndpoint? = null
            for ((index, endpoint) in candidates.withIndex()) {
                try {
                    response = SyncClient(pairing, endpoint).sync(request)
                        ?: throw SyncException.BadResponse(0, "空响应")
                    confirmed = endpoint
                    break
                } catch (e: SyncException.Network) {
                    // 仅网络错误换候选；401 / 协议 / 解密错误不在此捕获，直接交给外层。
                    if (index == candidates.lastIndex) {
                        throw LanDiscovery.allCandidatesFailed(candidates.size, e)
                    }
                    LanLog.w(
                        "同步端点 ${endpoint.host}:${endpoint.port} 网络失败（${e.message}），尝试下一个候选"
                    )
                }
            }
            val finalResponse = response
                ?: throw LanDiscovery.allCandidatesFailed(candidates.size, null)
            val finalEndpoint = confirmed ?: throw LanDiscovery.noCandidateFailure()
            val merged = MergeEngine.merge(request, finalResponse, now)
            applyMerged(merged, now)
            // 成功（鉴权 + 解密 + 合并均通过）：记录最近成功端点，供下次优先尝试。
            settings.updatePairedEndpoint(finalEndpoint.host, finalEndpoint.port)
            _state.value = SyncState.Ok(now)
            SyncResult.Success(now)
        } catch (e: SyncException.Unauthorized) {
            settings.clearPaired()
            _state.value = SyncState.Unpaired
            SyncResult.Unpaired
        } catch (e: CancellationException) {
            // 协程被取消（如自动循环停止/页面销毁）：不留下虚假的 Running 状态。
            _state.value = SyncState.Idle
            throw e
        } catch (e: SyncException) {
            _state.value = SyncState.Error(e.message ?: "sync failed")
            SyncResult.Failure(e.message ?: "sync failed")
        } catch (e: Exception) {
            _state.value = SyncState.Error(e.message ?: e.javaClass.simpleName)
            SyncResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 前台期间自动同步（协议 §7）：interval=true 时每 5 分钟一次循环；
     * interval=false 停止循环（进入前台的单次同步由 MainActivity 的 ON_START 触发）。
     */
    fun enableAutoForeground(interval: Boolean) {
        autoJob?.cancel()
        autoJob = null
        if (interval) {
            autoJob = scope.launch {
                while (isActive) {
                    runCatching { syncOnce() }
                    delay(AUTO_SYNC_INTERVAL_SECONDS * 1000L)
                }
            }
        }
    }

    companion object {
        /** 前台期间每 5 分钟自动同步一次（协议 §7）。 */
        const val AUTO_SYNC_INTERVAL_SECONDS = 300L
    }
}
