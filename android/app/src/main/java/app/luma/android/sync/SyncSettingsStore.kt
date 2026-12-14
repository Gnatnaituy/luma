package app.luma.android.sync

import android.content.Context
import android.os.Build
import app.luma.android.core.crypto.SecretBox
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.store.FileStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.UUID

/**
 * 同步设置存储（契约 §3.7/§3.8 的配套设置）。
 *
 * - 配对信息（host/port/macDeviceId/key/token/myDeviceId/deviceName/seedHost/seedPort）经
 *   [SecretBox] 加密落盘；未配对时这些字段均为 null；
 * - `host/port` = 最近成功端点（last-known-good，同步/传输/配对成功后刷新）；
 *   `seedHost/seedPort` = 配对二维码/手动文本里的初始地址（回退链末端，配对后不再改变）。
 *   旧版密文没有 seed 字段，读取时回退为 host/port；
 * - 本机 deviceId 在首次访问时生成 UUID 并持久化（“安装时生成”），
 *   deviceName = Build.MODEL；
 * - 另含自动同步开关与「同步两步验证密钥」开关（默认均关闭）。
 */
class SyncSettingsStore(context: Context) {

    /**
     * 已配对信息；构造自 [savePaired]，供 SyncClient / TransferClient / 候选解析使用。
     *
     * - [host]/[port]：最近成功端点（last-known-good），由 [updatePairedEndpoint] 刷新；
     * - [seedHost]/[seedPort]：配对初始地址（二维码/手动文本原始值），默认等于 host/port
     *   （兼容旧构造与旧密文）。
     */
    data class PairedInfo(
        val host: String,
        val port: Int,
        val macDeviceId: String,
        val key: ByteArray,
        val token: String,
        val myDeviceId: String,
        val deviceName: String,
        val seedHost: String = host,
        val seedPort: Int = port,
    ) {
        override fun equals(other: Any?): Boolean =
            other is PairedInfo &&
                host == other.host &&
                port == other.port &&
                macDeviceId == other.macDeviceId &&
                key.contentEquals(other.key) &&
                token == other.token &&
                myDeviceId == other.myDeviceId &&
                deviceName == other.deviceName &&
                seedHost == other.seedHost &&
                seedPort == other.seedPort

        override fun hashCode(): Int {
            var result = host.hashCode()
            result = 31 * result + port
            result = 31 * result + macDeviceId.hashCode()
            result = 31 * result + key.contentHashCode()
            result = 31 * result + token.hashCode()
            result = 31 * result + myDeviceId.hashCode()
            result = 31 * result + deviceName.hashCode()
            result = 31 * result + seedHost.hashCode()
            result = 31 * result + seedPort
            return result
        }
    }

    @Serializable
    private data class DeviceSettings(
        var deviceId: String? = null,
        var deviceName: String? = null,
        var autoSync: Boolean = false,
        var paired: Boolean = false,
    )

    /** 明文设置（无敏感信息），FileStore 持久化。 */
    private class DeviceStore(context: Context) :
        FileStore<DeviceSettings>(context, "sync-settings.json") {

        val cached: DeviceSettings = load(DeviceSettings())

        fun persist() {
            save(cached)
        }

        override fun encode(value: DeviceSettings): ByteArray =
            JsonCodec.json.encodeToString(DeviceSettings.serializer(), value).toByteArray(Charsets.UTF_8)

        override fun decode(bytes: ByteArray): DeviceSettings? =
            JsonCodec.json.decodeFromString(DeviceSettings.serializer(), bytes.decodeToString())
    }

    @Serializable
    private data class PairedJson(
        val host: String,
        val port: Int,
        val macDeviceId: String,
        val keyBase64Url: String,
        val token: String,
        val myDeviceId: String,
        val deviceName: String,
        /** 旧版密文没有这两个字段；读取时缺省回退 host/port。 */
        val seedHost: String? = null,
        val seedPort: Int? = null,
    )

    private val lock = Any()
    private val deviceStore = DeviceStore(context)
    private val secretBox = SecretBox(context, "sync-pairing.bin")
    private var pairing: PairedInfo? = loadPaired()

    /**
     * 配对信息被清除后的回调（手动解除配对或 401）：在 [clearPaired] 完成状态清理后、
     * 锁外调用，供 AppGraph 停止传输服务与 NSD 广告。回调异常只记日志，不影响解除配对结果。
     */
    @Volatile
    var onPairingCleared: (() -> Unit)? = null

    /** 本机设备 UUID（安装时生成并持久化）。 */
    val myDeviceId: String
        get() = synchronized(lock) {
            deviceStore.cached.deviceId ?: UUID.randomUUID().toString().also {
                deviceStore.cached.deviceId = it
                saveDeviceSettings()
            }
        }

    /** 本机设备名：Build.MODEL（首次访问时持久化）。 */
    val deviceName: String
        get() = synchronized(lock) {
            deviceStore.cached.deviceName ?: Build.MODEL.also {
                deviceStore.cached.deviceName = it
                saveDeviceSettings()
            }
        }

    /** 未配对时为 null。 */
    val paired: PairedInfo?
        get() = synchronized(lock) { pairing }

    /** 前台自动同步开关。 */
    var autoSyncEnabled: Boolean
        get() = deviceStore.cached.autoSync
        set(value) {
            synchronized(lock) {
                deviceStore.cached.autoSync = value
                saveDeviceSettings()
            }
        }

    /**
     * 配对成功后保存（token 来自 Mac 的 /v1/pair 响应，为 base64url 字符串，
     * 原样保存并用于 Authorization 头）。
     *
     * [host]/[port] 传实际成功的端点（last-known-good）；[seedHost]/[seedPort] 传
     * 二维码/手动文本里的初始地址（默认等于 host/port，兼容旧调用点）。
     */
    fun savePaired(
        host: String,
        port: Int,
        macDeviceId: String,
        key: ByteArray,
        token: String,
        seedHost: String = host,
        seedPort: Int = port,
    ) {
        synchronized(lock) {
            val info = PairedInfo(
                host = host,
                port = port,
                macDeviceId = macDeviceId,
                key = key,
                token = token,
                myDeviceId = myDeviceId,
                deviceName = deviceName,
                seedHost = seedHost,
                seedPort = seedPort,
            )
            // 先写密文再更新内存状态：写盘失败时保持旧状态，避免内存与落盘不一致。
            writePairingSecret(info)
            deviceStore.cached.paired = true
            saveDeviceSettings()
            pairing = info
        }
    }

    /**
     * 只更新最近成功端点（last-known-good）：保留 key/token/seed，校验地址与端口后加密写回。
     *
     * 线程安全（与 savePaired/clearPaired 共用 lock）；地址非法、未配对或写盘失败返回 false
     * 且不抛异常（避免影响同步/传输结果）。同一端点时直接返回 true，不重复写盘。
     */
    fun updatePairedEndpoint(host: String, port: Int): Boolean {
        val normalizedHost = LanDiscovery.normalizeHost(host) ?: return false
        if (port !in 1..65535) return false
        synchronized(lock) {
            val current = pairing ?: return false
            if (current.host == normalizedHost && current.port == port) return true
            val updated = current.copy(host = normalizedHost, port = port)
            return try {
                writePairingSecret(updated)
                pairing = updated
                true
            } catch (e: Exception) {
                LanLog.w("更新最近成功端点失败（$normalizedHost:$port）", e)
                false
            }
        }
    }

    /** 撤销/失效（401）时清空配对信息；此后字段回到 null，并在锁外触发 [onPairingCleared]。 */
    fun clearPaired() {
        synchronized(lock) {
            deviceStore.cached.paired = false
            saveDeviceSettings()
            pairing = null
            // 覆写密文为空字节：解密结果为空 → loadPaired() 解析失败 → 视为未配对。
            runCatching { secretBox.write(ByteArray(0)) }
        }
        val callback = onPairingCleared
        if (callback != null) {
            runCatching { callback() }
                .onFailure { LanLog.w("onPairingCleared 回调异常", it) }
        }
    }

    /** 把 [PairedInfo] 序列化为密文写入 [secretBox]（调用方需持有 [lock]）。 */
    private fun writePairingSecret(info: PairedInfo) {
        secretBox.write(encodePairedPayload(info).toByteArray(Charsets.UTF_8))
    }

    private fun loadPaired(): PairedInfo? {
        if (!deviceStore.cached.paired) return null
        val bytes = runCatching { secretBox.read() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        return decodePairedPayload(bytes.decodeToString())
    }

    private fun saveDeviceSettings() {
        deviceStore.persist()
    }

    internal companion object {
        /**
         * 把 [PairedInfo] 编码为待加密的明文 JSON（纯函数，JVM 可测；调用方必须经 [SecretBox] 落盘）。
         * 旧版格式只有 host/port，没有 seedHost/seedPort；新版同时写出两者。
         */
        internal fun encodePairedPayload(info: PairedInfo): String = JsonCodec.json.encodeToString(
            PairedJson.serializer(),
            PairedJson(
                host = info.host,
                port = info.port,
                macDeviceId = info.macDeviceId,
                keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(info.key),
                token = info.token,
                myDeviceId = info.myDeviceId,
                deviceName = info.deviceName,
                seedHost = info.seedHost,
                seedPort = info.seedPort,
            ),
        )

        /**
         * 解析密文明文 JSON（纯函数，JVM 可测）：
         * - 旧密文缺少 seedHost/seedPort → 回退 host/port；
         * - seed 字段损坏/非法（非局域网、端口越界）→ 同样回退 host/port，不影响已配对可用性；
         * - 必需字段缺失或 JSON 损坏 → 返回 null（视为未配对）。
         */
        internal fun decodePairedPayload(text: String): PairedInfo? {
            val json = runCatching {
                Json.parseToJsonElement(text).jsonObject
            }.getOrNull() ?: return null
            val host = json.strOrNull("host") ?: return null
            val port = json["port"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: return null
            val macDeviceId = json.strOrNull("macDeviceId") ?: return null
            val key = json.strOrNull("keyBase64Url")
                ?.let { Pairing.decodeBase64Url(it) }
                ?.takeIf { it.size == Pairing.KEY_LENGTH_BYTES }
                ?: return null
            val token = json.strOrNull("token") ?: return null
            val myDeviceId = json.strOrNull("myDeviceId") ?: return null
            val deviceName = json.strOrNull("deviceName") ?: return null
            val seedHost = json.strOrNull("seedHost")?.let { LanDiscovery.normalizeHost(it) } ?: host
            val seedPort = json["seedPort"]?.jsonPrimitive?.doubleOrNull?.toInt()
                ?.takeIf { it in 1..65535 }
                ?: port
            return PairedInfo(host, port, macDeviceId, key, token, myDeviceId, deviceName, seedHost, seedPort)
        }
    }
}

private fun kotlinx.serialization.json.JsonObject.strOrNull(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull
