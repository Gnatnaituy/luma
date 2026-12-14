package app.luma.android.sync

import app.luma.android.core.json.JsonCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** 网络与协议错误映射为密封类型（契约 §3.8）。 */
sealed class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /**
     * 无法连接/超时/DNS 等 IO 层错误。
     *
     * [message] 供「全部候选都失败」等场景替换为可操作文案；缺省按 cause 生成。
     */
    class Network(cause: Throwable, message: String? = null) : SyncException(
        message ?: networkFailureMessage(cause),
        cause,
    )

    init {
        // 现场排查通道：所有协议错误都落到 logcat（tag: LumaSync）。
        LanLog.w("${this.javaClass.simpleName}: $message", cause)
    }

    /** 401：token 无效或已被 Mac 端撤销，调用方应清空配对信息并提示重新配对（协议 §8）。 */
    class Unauthorized : SyncException("配对已被撤销或 token 无效（401）")

    /** 非 2xx 的其它 HTTP 响应（含 400 解密失败）。 */
    class BadResponse(val statusCode: Int, message: String) : SyncException("服务端返回 $statusCode：$message")

    /** 对端 protocol 高于本端支持：提示升级，不盲同步（协议 §8）。 */
    class UnsupportedProtocol(val remoteProtocol: Int) :
        SyncException("对端协议版本 $remoteProtocol 高于本端支持的 ${SyncProtocol.VERSION}，请先升级应用")

    /** 加密信封异常（本地加解密失败/响应不是合法信封）。 */
    class Crypto(message: String, cause: Throwable? = null) : SyncException(message, cause)
}

/** [SyncException.Network] 的默认文案：超时给出同 Wi-Fi / OEM 联网权限提示，其余保留底层原因。 */
private fun networkFailureMessage(cause: Throwable): String = when (cause) {
    is java.net.SocketTimeoutException ->
        "网络错误：连接超时（$cause）。请确认手机与 Mac 在同一 Wi-Fi，" +
            "并在系统设置里允许 Luma 的无线数据网络（部分 OPPO/一加/vivo 机型默认关闭未知来源应用的联网权限）。"
    else -> "网络错误：${cause.message ?: cause.javaClass.simpleName}"
}

/** POST /v1/pair 的结果。 */
sealed interface PairResult {
    data class Success(val token: String, val macDeviceName: String, val protocol: Int) : PairResult
    data class Failure(val error: SyncException) : PairResult
}

/**
 * OkHttp 同步客户端（契约 §3.8）。
 *
 * - pair：POST /v1/pair，明文 JSON，proof 证明持有配对 key；
 * - sync：POST /v1/sync，请求/响应体均为 {nonce, ciphertext} base64 信封，
 *   AES-256-GCM，AAD="/v1/sync"，密钥由两端设备 id 独立派生（协议 §3）；
 * - 错误一律映射为 [SyncException] 密封子类；
 * - [endpoint] 默认取 `pairing.host:port`（last-known-good）；候选回退由上层逐端点构造本类发起。
 */
class SyncClient(
    private val pairing: SyncSettingsStore.PairedInfo,
    /** 本次请求使用的端点；null 时取 pairing.host:port（最近成功端点）。 */
    private val endpoint: LanEndpoint? = null,
) {

    suspend fun pair(deviceId: String, deviceName: String, platform: String): PairResult =
        withContext(Dispatchers.IO) {
            val proofBase64 = Base64.getEncoder()
                .encodeToString(Pairing.proof(pairing.key, deviceId, deviceName, platform))
            val body = buildJsonObject {
                put("deviceId", deviceId)
                put("deviceName", deviceName)
                put("platform", platform)
                put("proof", proofBase64)
            }.toString()
            try {
                httpClient.newCall(
                    Request.Builder()
                        .url(baseUrl() + SyncProtocol.PATH_PAIR)
                        .post(body.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                ).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use PairResult.Failure(SyncException.BadResponse(response.code, "pair rejected"))
                    }
                    val text = response.body?.string()
                        ?: return@use PairResult.Failure(SyncException.BadResponse(response.code, "empty body"))
                    val obj = runCatching { JsonCodec.json.parseToJsonElement(text).jsonObject }.getOrNull()
                        ?: return@use PairResult.Failure(SyncException.BadResponse(response.code, "malformed JSON"))
                    val token = obj.str("token")
                        ?: return@use PairResult.Failure(SyncException.BadResponse(response.code, "missing token"))
                    val protocol = obj["protocol"]?.jsonPrimitive?.intOrNull ?: SyncProtocol.VERSION
                    if (protocol > SyncProtocol.VERSION) {
                        return@use PairResult.Failure(SyncException.UnsupportedProtocol(protocol))
                    }
                    PairResult.Success(token, obj.str("deviceName") ?: "", protocol)
                }
            } catch (e: IOException) {
                PairResult.Failure(SyncException.Network(e))
            }
        }

    suspend fun sync(envelope: SyncEnvelope): SyncEnvelope? = withContext(Dispatchers.IO) {
        val sealedBody = seal(JsonCodec.json.encodeToString(SyncEnvelope.serializer(), envelope))
        try {
            httpClient.newCall(
                Request.Builder()
                    .url(baseUrl() + SyncProtocol.PATH_SYNC)
                    .header("Authorization", "${SyncProtocol.AUTH_SCHEME} ${pairing.token}")
                    .post(sealedBody.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            ).execute().use { response ->
                when {
                    response.code == 401 -> throw SyncException.Unauthorized()
                    !response.isSuccessful -> throw SyncException.BadResponse(response.code, "sync rejected")
                }
                val body = response.body?.string()
                    ?: throw SyncException.BadResponse(response.code, "empty body")
                val plaintext = unseal(body)
                val parsed = runCatching {
                    JsonCodec.json.decodeFromString(SyncEnvelope.serializer(), plaintext)
                }.getOrElse { throw SyncException.BadResponse(response.code, "malformed envelope") }
                if (parsed.protocol > SyncProtocol.VERSION) throw SyncException.UnsupportedProtocol(parsed.protocol)
                parsed
            }
        } catch (e: IOException) {
            throw SyncException.Network(e)
        }
    }

    // ---- 加密封包/解包（协议 §3） ----

    private fun seal(plaintext: String): String {
        val key = Pairing.deriveAeadKey(pairing.key, pairing.macDeviceId, pairing.myDeviceId)
        return AeadEnvelope.seal(plaintext.toByteArray(Charsets.UTF_8), key, SyncProtocol.AAD_SYNC)
    }

    private fun unseal(body: String): String {
        val key = Pairing.deriveAeadKey(pairing.key, pairing.macDeviceId, pairing.myDeviceId)
        val plaintext = AeadEnvelope.open(body, key, SyncProtocol.AAD_SYNC)
            ?: throw SyncException.Crypto("响应解密失败（密钥、AAD 或信封格式不匹配）")
        return String(plaintext, Charsets.UTF_8)
    }

    private fun baseUrl(): String {
        val target = endpoint ?: LanEndpoint(pairing.host, pairing.port)
        return LanDiscovery.httpBaseUrl(target.host, target.port)
    }

    private fun kotlinx.serialization.json.JsonObject.str(name: String): String? =
        this[name]?.jsonPrimitive?.contentOrNull

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
