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
 * - 配对信息（host/port/macDeviceId/key/token/myDeviceId/deviceName）经
 *   [SecretBox] 加密落盘；未配对时这些字段均为 null；
 * - 本机 deviceId 在首次访问时生成 UUID 并持久化（“安装时生成”），
 *   deviceName = Build.MODEL；
 * - 另含自动同步开关与「同步两步验证密钥」开关（默认均关闭）。
 */
class SyncSettingsStore(context: Context) {

    /** 已配对信息；构造自 [savePaired]，供 SyncClient 使用。 */
    data class PairedInfo(
        val host: String,
        val port: Int,
        val macDeviceId: String,
        val key: ByteArray,
        val token: String,
        val myDeviceId: String,
        val deviceName: String,
    ) {
        override fun equals(other: Any?): Boolean =
            other is PairedInfo &&
                host == other.host &&
                port == other.port &&
                macDeviceId == other.macDeviceId &&
                key.contentEquals(other.key) &&
                token == other.token &&
                myDeviceId == other.myDeviceId &&
                deviceName == other.deviceName

        override fun hashCode(): Int {
            var result = host.hashCode()
            result = 31 * result + port
            result = 31 * result + macDeviceId.hashCode()
            result = 31 * result + key.contentHashCode()
            result = 31 * result + token.hashCode()
            result = 31 * result + myDeviceId.hashCode()
            result = 31 * result + deviceName.hashCode()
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
    )

    private val lock = Any()
    private val deviceStore = DeviceStore(context)
    private val secretBox = SecretBox(context, "sync-pairing.bin")
    private var pairing: PairedInfo? = loadPaired()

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
     */
    fun savePaired(host: String, port: Int, macDeviceId: String, key: ByteArray, token: String) {
        val info = PairedInfo(host, port, macDeviceId, key, token, myDeviceId, deviceName)
        val json = JsonCodec.json.encodeToString(
            PairedJson.serializer(),
            PairedJson(
                host = host,
                port = port,
                macDeviceId = macDeviceId,
                keyBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(key),
                token = token,
                myDeviceId = info.myDeviceId,
                deviceName = info.deviceName,
            ),
        )
        secretBox.write(json.toByteArray(Charsets.UTF_8))
        synchronized(lock) {
            deviceStore.cached.paired = true
            saveDeviceSettings()
            pairing = info
        }
    }

    /** 撤销/失效（401）时清空配对信息；此后字段回到 null。 */
    fun clearPaired() {
        synchronized(lock) {
            deviceStore.cached.paired = false
            saveDeviceSettings()
            pairing = null
        }
        // 覆写密文为空字节：解密结果为空 → loadPaired() 解析失败 → 视为未配对。
        runCatching { secretBox.write(ByteArray(0)) }
    }

    private fun loadPaired(): PairedInfo? {
        if (!deviceStore.cached.paired) return null
        val bytes = runCatching { secretBox.read() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val json = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull() ?: return null
        val host = json.str("host") ?: return null
        val port = json["port"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: return null
        val macDeviceId = json.str("macDeviceId") ?: return null
        val key = json.str("keyBase64Url")?.let { Pairing.decodeBase64Url(it) } ?: return null
        val token = json.str("token") ?: return null
        val myDeviceId = json.str("myDeviceId") ?: return null
        val deviceName = json.str("deviceName") ?: return null
        return PairedInfo(host, port, macDeviceId, key, token, myDeviceId, deviceName)
    }

    private fun saveDeviceSettings() {
        deviceStore.persist()
    }

    private fun kotlinx.serialization.json.JsonObject.str(name: String): String? =
        this[name]?.jsonPrimitive?.contentOrNull
}
