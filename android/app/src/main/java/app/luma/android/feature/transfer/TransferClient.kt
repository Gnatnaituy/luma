package app.luma.android.feature.transfer

import app.luma.android.core.json.JsonCodec
import app.luma.android.core.l10n.L10n
import app.luma.android.sync.LanDiscovery
import app.luma.android.sync.LanEndpoint
import app.luma.android.sync.LanEndpointResolver
import app.luma.android.sync.LanLog
import app.luma.android.sync.SyncProtocol
import app.luma.android.sync.SyncSettingsStore
import app.luma.android.sync.lastKnownEndpoint
import app.luma.android.sync.seedEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/** 发送结果：失败已折算为展示文案（L10n），取消以异常向上传播。 */
sealed interface TransferSendResult {
    /** [remotePath] 为接收端本地路径（仅展示用）。 */
    data class Success(val remotePath: String) : TransferSendResult
    data class Failure(val reason: String) : TransferSendResult
}

/**
 * 传输客户端（发送方向，Mac 是服务端；协议 §3）。
 *
 * - OkHttp；目标端点每次发送前按回退链解析：发现（NSD）→ 最近成功端点 → 配对初始地址；
 *   token/密钥同同步协议；
 * - 只有 announce 阶段的**网络错误**才切换候选；announce 回包通过 AEAD 验证后固定该端点，
 *   后续 chunk / finish 不再换地址（chunk 中途失败直接报错，不重试换端点）；
 * - announce 回包 AEAD 验证通过即确认该端点就是已配对 Mac（即使本次被拒绝），
 *   通过 [onEndpointConfirmed] 通知调用方更新 last-known-good；
 * - 401 / 非 2xx / 响应异常不换候选；任一阶段（announce/chunk/finish）命中 401 时
 *   通过 [onUnauthorized] 通知调用方清配对（只回调一次），随后返回失败文案；
 * - announce → 逐 1MiB chunk（seq 递增，AAD = 目标含 `seq`）→ finish；
 * - 进度回调（confirmed/total）在调用方协程上下文触发；
 * - 取消支持：suspend + 每个 chunk 前协作检查，协程取消同时取消在途 HTTP 调用；
 * - 文件源由 UI 传入可重复打开的 [openStream]（SAF 的 ContentResolver 流即可，
 *   两遍流式读取：先 SHA-256 后分块，不整读入内存）。
 */
class TransferClient(
    private val paired: SyncSettingsStore.PairedInfo,
    /** 发现式寻址解析器；null 时只用 last-known-good → seed。 */
    private val endpointResolver: LanEndpointResolver? = null,
    /** announce 回包 AEAD 验证通过后回调确认的端点（调用方据此更新 last-known-good）。 */
    private val onEndpointConfirmed: ((LanEndpoint) -> Unit)? = null,
    /**
     * 任一阶段（announce/chunk/finish）命中 401 时回调一次：调用方应清配对
     * （经 SyncSettingsStore.onPairingCleared 停传输服务/NSD 广告并回到未配对 UI）。
     * 401 不换候选、不重试。
     */
    private val onUnauthorized: (() -> Unit)? = null,
) {

    /** 同一次发送内 401 只通知一次（announce/chunk/finish 共用）。 */
    private val unauthorizedNotified = AtomicBoolean(false)

    /**
     * 发送文件：`openStream` 会以「先算摘要、再读分块」被调用两次。
     * 读取中断（EOF 早于 size）按失败处理。
     */
    suspend fun sendFile(
        openStream: () -> InputStream,
        name: String,
        size: Long,
        mime: String,
        onProgress: (confirmedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TransferSendResult {
        val id = newTransferId()
        val digest = try {
            openStream().use { TransferDigest.sha256Hex(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failure(L10n.t(zh = "文件无法读取", en = "File is unreadable"))
        }
        val metadata = TransferMetadata(
            id = id,
            kind = TransferProtocol.KIND_FILE,
            name = name,
            size = size.toDouble(),
            mime = mime,
            sha256 = digest,
        )
        return run(metadata, openStream, onProgress)
    }

    /** 发送文本片段：kind=text，name=`text-HHmmss`，UTF-8 字节数即 size（协议 §3）。 */
    suspend fun sendText(
        text: String,
        onProgress: (confirmedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TransferSendResult {
        val data = text.toByteArray(Charsets.UTF_8)
        val stamp = LocalTime.now().format(STAMP_FORMAT)
        val metadata = TransferMetadata(
            id = newTransferId(),
            kind = TransferProtocol.KIND_TEXT,
            name = "text-$stamp",
            size = data.size.toDouble(),
            mime = "text/plain",
            sha256 = TransferDigest.sha256Hex(data),
        )
        return run(metadata, { ByteArrayInputStream(data) }, onProgress)
    }

    // MARK: - announce → chunks → finish

    private suspend fun run(
        metadata: TransferMetadata,
        openStream: () -> InputStream,
        onProgress: (confirmedBytes: Long, totalBytes: Long) -> Unit,
    ): TransferSendResult {
        val key = TransferCrypto.deriveKey(paired)
        val total = metadata.byteSize
        try {
            currentCoroutineContext().ensureActive()

            // 发送前解析候选：发现 → 最近成功端点 → 配对初始地址（仅网络错误才换候选）。
            val candidates = resolveCandidates()
            if (candidates.isEmpty()) return failure(noCandidateMessage())

            val announceWire = JsonCodec.json.encodeToString(TransferMetadata.serializer(), metadata)
            // announce 阶段：仅网络错误换候选；401/非 2xx/响应异常不换地址。
            var confirmedEndpoint: LanEndpoint? = null
            var announce: Exchange? = null
            for ((index, candidate) in candidates.withIndex()) {
                try {
                    announce = exchange(
                        TransferProtocol.ROUTE_ANNOUNCE,
                        announceWire.toByteArray(Charsets.UTF_8),
                        key,
                        candidate,
                    )
                    confirmedEndpoint = candidate
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (!currentCoroutineContext().isActive) throw e
                    LanLog.w(
                        "传输 announce 候选 ${candidate.host}:${candidate.port} 网络失败" +
                            "（${e.message ?: e.javaClass.simpleName}）"
                    )
                    if (index == candidates.lastIndex) {
                        return failure(allCandidatesFailedMessage(candidates.size))
                    }
                }
            }
            val endpoint = confirmedEndpoint
            val announceExchange = announce
            if (endpoint == null || announceExchange == null) {
                return failure(allCandidatesFailedMessage(candidates.size))
            }

            statusFailure(announceExchange)?.let { return it }
            val announcePlain = openBody(announceExchange, key, TransferProtocol.ROUTE_ANNOUNCE)
                ?: return failureMalformedResponse()
            // 回包 AEAD 验证通过：该端点确为已配对 Mac（即使本次被拒绝，也说明端点可达且鉴权成功）。
            // 通知调用方更新 last-known-good；后续 chunk/finish 固定使用该端点，不再换地址。
            runCatching { onEndpointConfirmed?.invoke(endpoint) }
                .onFailure { LanLog.w("更新最近成功端点回调异常", it) }
            LanLog.i("传输端点已确认：${endpoint.host}:${endpoint.port}")
            val announceObject = parseObject(announcePlain) ?: return failureMalformedResponse()
            val accepted = announceObject.boolean("accepted") ?: return failureMalformedResponse()
            if (!accepted) {
                val reason = announceObject.string("reason") ?: ""
                return failure(
                    L10n.t(zh = "对方拒绝接收：$reason", en = "The peer declined: $reason")
                )
            }

            // chunks（seq 递增，AAD 含 seq）
            if (total > 0) {
                openStream().use { stream ->
                    val buffer = ByteArray(TransferProtocol.CHUNK_BYTES)
                    var confirmed = 0L
                    var seq = 0
                    while (confirmed < total) {
                        currentCoroutineContext().ensureActive()
                        val wanted = minOf(TransferProtocol.CHUNK_BYTES.toLong(), total - confirmed).toInt()
                        if (!readExactly(stream, buffer, wanted)) {
                            return failure(
                                L10n.t(zh = "文件读取中断", en = "The file ended early")
                            )
                        }
                        val target = "${TransferProtocol.ROUTE_CHUNK}?sid=${metadata.id}&seq=$seq"
                        val chunk = exchange(target, buffer.copyOf(wanted), key, endpoint)
                        statusFailure(chunk)?.let { return it }
                        val chunkPlain = openBody(chunk, key, target) ?: return failureMalformedResponse()
                        val chunkObject = parseObject(chunkPlain) ?: return failureMalformedResponse()
                        if (chunkObject.boolean("ok") != true) return failureMalformedResponse()
                        confirmed += wanted
                        onProgress(confirmed, total)
                        seq++
                    }
                }
            }

            // finish
            val finishTarget = "${TransferProtocol.ROUTE_FINISH}?sid=${metadata.id}"
            val finish = exchange(finishTarget, "{}".toByteArray(Charsets.UTF_8), key, endpoint)
            statusFailure(finish)?.let { return it }
            val finishPlain = openBody(finish, key, finishTarget) ?: return failureMalformedResponse()
            val finishObject = parseObject(finishPlain) ?: return failureMalformedResponse()
            if (finishObject.boolean("ok") != true) {
                return failure(L10n.t(zh = "对方校验失败", en = "The peer could not verify the transfer"))
            }
            return TransferSendResult.Success(finishObject.string("path") ?: "")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // 协程已被取消（在途调用被 cancel）时让取消语义正常传播。
            if (!currentCoroutineContext().isActive) throw e
            return failure(
                L10n.t(
                    zh = "网络错误：${e.message ?: e.javaClass.simpleName}",
                    en = "Network error: ${e.message ?: e.javaClass.simpleName}",
                )
            )
        } catch (e: Exception) {
            return failure(
                L10n.t(
                    zh = "发送失败：${e.message ?: e.javaClass.simpleName}",
                    en = "Send failed: ${e.message ?: e.javaClass.simpleName}",
                )
            )
        }
    }

    /** 单次加密请求；返回状态码与回包文本（回包同样是 `{nonce, ciphertext}` 信封）。 */
    private suspend fun exchange(
        target: String,
        payload: ByteArray,
        key: ByteArray,
        endpoint: LanEndpoint,
    ): Exchange {
        val wire = TransferCrypto.seal(payload, key, target)
        val call = httpClient.newCall(
            Request.Builder()
                .url(LanDiscovery.httpBaseUrl(endpoint.host, endpoint.port) + target)
                .header("Authorization", "${SyncProtocol.AUTH_SCHEME} ${paired.token}")
                .post(wire.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        )
        // 协程取消时同步取消在途 HTTP 调用（协作取消的另一半）。
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            return withContext(Dispatchers.IO) {
                call.execute().use { response ->
                    Exchange(response.code, response.body?.string())
                }
            }
        } finally {
            handle.dispose()
        }
    }

    /** 状态检查：401（配对被撤销/令牌无效）与其它非 2xx 折算为可展示文案。 */
    private fun statusFailure(exchange: Exchange): TransferSendResult? = when {
        exchange.status == STATUS_UNAUTHORIZED -> {
            notifyUnauthorizedOnce()
            failure(
                L10n.t(
                    zh = "配对已被撤销或 token 无效，请重新配对",
                    en = "Pairing was revoked or the token is invalid; pair again",
                )
            )
        }

        exchange.status / 100 != 2 -> failure(
            L10n.t(
                zh = "服务端返回 HTTP ${exchange.status}",
                en = "The peer returned HTTP ${exchange.status}",
            )
        )

        else -> null
    }

    /** 401 通知调用方清配对；同一实例只通知一次，回调异常只记日志（不掩盖失败文案）。 */
    private fun notifyUnauthorizedOnce() {
        if (!unauthorizedNotified.compareAndSet(false, true)) return
        runCatching { onUnauthorized?.invoke() }
            .onFailure { LanLog.w("401 回调（清配对）异常", it) }
    }

    /** 解密回包信封（状态已由 [statusFailure] 检查过）。 */
    private fun openBody(exchange: Exchange, key: ByteArray, target: String): String? {
        val body = exchange.body ?: return null
        return TransferCrypto.open(body, key, target)?.decodeToString()
    }

    private fun parseObject(text: String): TransferObject? =
        runCatching { TransferObject(JsonCodec.json.parseToJsonElement(text).jsonObject) }.getOrNull()

    private class TransferObject(private val obj: kotlinx.serialization.json.JsonObject) {
        fun boolean(name: String): Boolean? = obj[name]?.jsonPrimitive?.booleanOrNull
        fun string(name: String): String? = obj[name]?.jsonPrimitive?.contentOrNull
    }

    private fun readExactly(stream: InputStream, buffer: ByteArray, wanted: Int): Boolean {
        var filled = 0
        while (filled < wanted) {
            val read = stream.read(buffer, filled, wanted - filled)
            if (read <= 0) return false
            filled += read
        }
        return true
    }

    /** 发送前候选顺序：发现 → 最近成功端点 → 配对初始地址；无 resolver 时退化为后两者。 */
    private suspend fun resolveCandidates(): List<LanEndpoint> =
        endpointResolver?.candidatesFor(paired)
            ?: LanDiscovery.orderCandidates(
                discovered = emptyList(),
                lastKnown = paired.lastKnownEndpoint(),
                seed = paired.seedEndpoint(),
            )

    private fun noCandidateMessage(): String = L10n.t(
        zh = "无法连接 Mac：配对信息中没有可用的局域网地址，请重新配对。",
        en = "Can't reach your Mac: no usable LAN address in the pairing info. Pair again.",
    )

    private fun allCandidatesFailedMessage(attempted: Int): String = L10n.t(
        zh = "无法连接 Mac（已尝试 $attempted 个地址）。请确认手机与 Mac 在同一 Wi-Fi（非访客/AP 隔离网络）、" +
            "Mac 端已开启局域网同步、关闭 VPN；Android 模拟器不支持 mDNS 发现，请用真机；" +
            "并在系统设置里允许 Luma 使用无线网络（部分 OPPO/一加/vivo 机型默认关闭未知来源应用的联网权限），" +
            "macOS 首次使用时请允许「本地网络」访问。",
        en = "Can't reach your Mac (tried $attempted ${if (attempted == 1) "address" else "addresses"}). " +
            "Make sure both devices are on the same Wi-Fi (not a guest/isolated network), LAN Sync is on in Luma for Mac, " +
            "and VPN is off; Android emulators do not support mDNS discovery — use a real device; " +
            "allow Luma to use the network in system settings (some OPPO/OnePlus/vivo models block it by default), " +
            "and allow Local Network access on macOS the first time.",
    )

    private fun failure(message: String): TransferSendResult = TransferSendResult.Failure(message)

    private fun failureMalformedResponse(): TransferSendResult =
        TransferSendResult.Failure(
            L10n.t(zh = "对方响应异常", en = "Unexpected response from the peer")
        )

    private data class Exchange(val status: Int, val body: String?)

    companion object {
        private val STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HHmmss", Locale.US)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val STATUS_UNAUTHORIZED = 401

        private val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
