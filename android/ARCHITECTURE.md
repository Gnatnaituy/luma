# Android 端架构契约

本文是 Android 端各模块的**实现契约**。骨架/核心/同步层先落地，四个功能模块并行开发时以本文签名为准，不得私自改动核心包的公开 API；发现契约本身有问题，先在本文档修正并同步所有受影响模块。

上层规范：`../docs/sync-protocol.md`（同步协议 v1，两端共同遵守，含 fixtures 一致性测试要求）。

## 1. 工程与技术栈

- 单模块 `:app`，Gradle Kotlin DSL + version catalog（`gradle/libs.versions.toml`）。
- Kotlin 2.0.x、AGP 8.x、JDK 21 工具链、`compileSdk = 36`、`minSdk = 26`、`targetSdk = 36`。
- 依赖（仅这些，禁止引入其它第三方库）：Compose BOM + Material 3 + activity-compose + navigation-compose + lifecycle-runtime-compose、OkHttp 4.12.x、kotlinx-serialization-json 1.7.x、zxing:core 3.5.x、CameraX（camera-camera2 + camera-lifecycle + camera-view，仅扫码页用）。
- 不使用：Room、Hilt/Koin、DataStore、WorkManager、ML Kit、Retrofit、Coil。
- `androidx.compose` 编译器走 Kotlin 2.0 的 compose-compiler Gradle 插件（`org.jetbrains.kotlin.plugin.compose`）。
- 发现式寻址只用系统 `android.net.nsd.NsdManager`（API 26+）与 `android.net.wifi.WifiManager.MulticastLock`（仅旧系统短暂持有），不引入第三方发现库。
- Manifest 权限：现有 `INTERNET` 之外新增 `CHANGE_WIFI_MULTICAST_STATE`（仅 API < 34 的 NSD 解析短暂持 `MulticastLock`）、`ACCESS_NETWORK_STATE` 与 `ACCESS_WIFI_STATE`（当前代码未直接调用，为后续监听网络切换/刷新候选端点预留），均属普通权限。**不申请**定位、`NEARBY_WIFI_DEVICES` 或 `ACCESS_LOCAL_NETWORK`：NSD 浏览在 API 26–36 不需要定位权限；targetSdk 36 通过 `INTERNET` 获得本地网络访问（API 37 / Android 17 对 targetSdk 37+ 才强制本地网络权限，届时另行评估）。
- 系统分享入口（`ACTION_SEND`/`ACTION_SEND_MULTIPLE`）与快捷设置磁贴（`SyncTileService`）**不新增 `uses-permission`**：`content://` 依赖分享方临时读授权；磁贴 service 用签名级权限 `android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"` 由系统绑定（详见 `MANIFEST_ADDITIONS.md`）。

## 2. 包结构与所有权

```
app/src/main/java/app/luma/android/
├── LumaApp.kt                    # Application；创建 AppGraph
├── MainActivity.kt                # 单 Activity + Compose 导航；系统分享入口（SEND/SEND_MULTIPLE）与待发送队列
├── SyncTileService.kt             # 整合层：快捷设置磁贴（触发 SyncCoordinator.syncOnce，反映同步状态）
├── AppGraph.kt                    # 手工依赖装配（骨架层）
├── core/
│   ├── l10n/L10n.kt              # 骨架层
│   ├── json/JsonCodec.kt         # 骨架层
│   ├── store/FileStore.kt        # 骨架层
│   ├── crypto/SecretBox.kt       # 骨架层（Keystore AES-GCM 文件加密）
│   └── ui/
│       ├── LumaTheme.kt          # 骨架层：ColorOS 风格色板/排版/形状
│       └── LumaComponents.kt     # 骨架层：页面头部、卡片、列表行、图标块、表单、导航
├── sync/
│   ├── SyncModels.kt             # 骨架层：SyncRecord/SyncDataset/SyncEnvelope
│   ├── MergeEngine.kt            # 骨架层：纯函数合并（协议 §6）
│   ├── SyncMetaStore.kt          # 骨架层：id→元数据 墓碑管理
│   ├── SyncableStore.kt          # 骨架层：功能店同步契约接口
│   ├── Pairing.kt                # 骨架层：URI 解析/proof/HKDF（纯函数）
│   ├── SyncClient.kt             # 骨架层：OkHttp /v1/sync、/v1/pair 调用（可指定端点）
│   ├── AeadEnvelope.kt           # 骨架层：同步/传输共用的 AES-GCM 信封
│   ├── SyncCoordinator.kt        # 骨架层：建信封、应用合并、候选回退、时机调度
│   ├── SyncSettingsStore.kt      # 骨架层：配对信息（seed/last-known，SecretBox 加密存储）
│   ├── LanDiscovery.kt           # 骨架层：DNS-SD 常量/TXT/地址/候选排序纯函数、LanEndpoint、
│   │                             #   LanEndpointDiscovery 接口、LanEndpointResolver（Mutex + 短缓存）
│   ├── NsdMacEndpointDiscovery.kt # 骨架层：NsdManager 发现 Mac（API 34+ 回调 / 旧系统串行 resolve）
│   └── LanServiceAdvertiser.kt   # 骨架层：TransferServer 运行期间广播 _luma._tcp（role=android）
├── feature/
│   ├── calendar/                 # 日历功能模块
│   ├── stocks/                   # 股票功能模块
│   ├── twofactor/                # 两步验证功能模块
│   └── transfer/                 # 文件传输功能模块（TransferServer 运行期间注册 NSD 广告；
│                                 #   SharePayload.kt = 系统分享解析/缓存落地纯逻辑）
└── settings/SettingsScreen.kt    # 整合层（设置 + 配对扫码 + 连接诊断）
```

## 3. 核心契约（骨架层实现，功能模块消费）

### 3.1 L10n

```kotlin
object L10n {
  val language: Language            // 跟随系统：locale 以 "zh" 开头 → ZH，否则 EN
  fun t(zh: String, en: String): String
}
enum class Language { ZH, EN }
```

### 3.2 JsonCodec

```kotlin
object JsonCodec {
  val json: Json   // ignoreUnknownKeys=true, encodeDefaults=true, isLenient=true
}
```

### 3.3 FileStore（本地持久化基类）

```kotlin
abstract class FileStore<T : Any>(protected val context: Context, fileName: String) {
  protected fun load(default: T): T                 // 读 filesDir/luma/<fileName>，损坏时返回 default
  protected fun save(value: T)                      // 原子写（tmp + rename）
}
```

### 3.4 SecretBox（密钥加密文件）

```kotlin
class SecretBox(context: Context, fileName: String) {
  fun read(): ByteArray?          // 无文件/解密失败返回 null
  fun write(bytes: ByteArray)     // AES-256-GCM，密钥在 Android Keystore（别名 "luma-secret-box"）
}
```

### 3.5 同步模型与合并（协议 §4–§6 的 Kotlin 形态）

```kotlin
@Serializable
data class SyncRecord(
  val id: String,
  val deviceId: String,
  val updatedAt: Double,          // epoch 秒，毫秒精度
  val deletedAt: Double? = null,
  val payload: JsonObject,       // 墓碑记录为空对象
)

@Serializable data class SyncDataset(val records: List<SyncRecord>)

@Serializable
data class SyncEnvelope(
  val protocol: Int = 1,
  val deviceId: String,
  val deviceName: String,
  val platform: String = "android",
  val appVersion: String,
  val syncedAt: Double,
  /** 传输服务端口；未监听时为 null（transfer-protocol.md §1 的前向兼容字段）。 */
  val transferPort: Int? = null,
  val datasets: Map<String, SyncDataset> = emptyMap(),
)

object MergeEngine {
  /** 合并结果信封保留 local 的头部字段原样，仅替换 datasets（协议 §6）。 */
  fun merge(local: SyncEnvelope, remote: SyncEnvelope, nowSeconds: Double): SyncEnvelope
}
```

`MergeEngine` 必须通过 `src/test/resources/fixtures/sync/*.json`（从 `docs/fixtures/sync/` 复制，构建时由 gradle task 自动同步拷贝）的全部用例：`merge(local, remote)` 与 `merged` 按语义相等（解析后逐 dataset、逐 id 对齐比较）。

### 3.6 功能店同步契约

```kotlin
interface SyncableStore {
  val datasetKey: String
  /** 当前存活记录 id 全集。 */
  fun liveIds(): Set<String>
  /** 由本地数据构造一条记录（meta 由协调器提供；墓碑时 payload 给空对象）。 */
  fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord
  /** 应用合并结果中的存活记录全集（内部做增删改并持久化；墓碑不传入）。 */
  fun applyRecords(records: List<SyncRecord>)
  /** 是否随信封发送（两步验证密钥店返回开关状态，其余恒 true）。 */
  fun eligibleForEnvelope(): Boolean
}

data class RecordMeta(val deviceId: String, val updatedAt: Double, val deletedAt: Double? = null)
```

**写戳义务**：功能店的每个增/删/改方法在持久化后必须回调：

```kotlin
var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)?
```

`SyncCoordinator` 启动时给所有店注入该回调；单例数据集（`*.dataSource`、`stocks.colorTheme`）id 固定 `"default"`。无 meta 的记录按协议 §5 引导规则取 `createdAt` 或首观测时刻。

`twofactor.secrets` 的「同步密钥」开关只由 `TwoFactorSecretStore`（`twofactor-sync-prefs.json`）持有：
`eligibleForEnvelope` 与 `applyRecords` 在店内部过滤，协调器不再维护第二份开关。

### 3.7 SyncCoordinator

```kotlin
class SyncCoordinator(
  context: Context,
  stores: List<SyncableStore>,
  settings: SyncSettingsStore,
  /** 传输服务端口；未监听返回 null，写入信封 transferPort。 */
  transferPortProvider: (() -> Int?)? = null,
  /** 发现式寻址解析器；null 时只用最近成功端点 + 配对初始地址（测试/旧接线兼容）。 */
  endpointResolver: LanEndpointResolver? = null,
) {
  val state: StateFlow<SyncState>          // Idle/Running/Ok(at)/Error(reason)/Unpaired
  fun buildEnvelope(nowSeconds: Double): SyncEnvelope
  fun applyMerged(envelope: SyncEnvelope, nowSeconds: Double)
  suspend fun syncOnce(): SyncResult        // 前台触发入口；完整跑 build→POST→merge→apply
  fun enableAutoForeground(interval: Boolean)
}
```

- 信封头部：`deviceId` = 安装时生成 UUID（存 settings）；`deviceName` = `Build.MODEL`；`transferPort` 来自注入的 provider。
- `applyMerged` 只把存活记录传给 `SyncableStore.applyRecords`；是否接收 `twofactor.secrets` 由该店自己按开关决定（协议 §5）。
- 墓碑清理按协议 §6（30 天）。
- **候选回退（协议 §1.4）**：`syncOnce()` 每次调用先解析候选端点：`endpointResolver.candidatesFor(pairing)` = 发现端点（≤2，本次 NSD 发现）→ `paired.host/port`（最近成功）→ `paired.seedHost/seedPort`（配对初始地址），去重、私网/端口校验、最多 4 个；`endpointResolver == null` 时只用最近成功端点 + 初始地址（发现为空）。发现由共享 `LanEndpointResolver` 串行化（同一时刻只开一个 NSD 会话，1 秒短缓存合并重复发现），失败/3 秒超时由 resolver 吞掉（返回空列表），不阻断同步。
- **逐候选请求与错误分类**：按候选顺序构造 `SyncClient(pairing, endpoint)` 逐个执行；**只有 `SyncException.Network`（连接失败/超时/IO）才切换到下一个候选**；`Unauthorized`（401）不换候选，立即 `settings.clearPaired()`（触发 `onPairingCleared`，停 `TransferServer` 与 NSD 广播）、状态 `Unpaired` 并返回 `SyncResult.Unpaired`；`BadResponse`/`Crypto`/`UnsupportedProtocol` 直接失败、不换候选。全部候选网络失败时返回可操作错误文案（`无法连接 Mac（已尝试 N 个地址）`：同一 Wi-Fi（非访客/AP 隔离）、Mac 已开启局域网同步、关闭 VPN、Android 模拟器不支持 mDNS、OEM 联网权限、macOS 本地网络访问），状态 `Error`。
- **缓存更新**：仅在鉴权成功且响应解密、合并并应用成功后，用本次实际成功的端点调用 `settings.updatePairedEndpoint(host, port)`；失败/401/被拒/解密失败一律不写缓存。
- **并发**：`syncOnce()` 用 `Mutex` 串行化；前台 `ON_START`、手动按钮与 5 分钟循环重叠触发时，后到者**等待在途同步结束并按最终状态返回结果**，不重复发请求、不交叉写状态；协程被取消时状态回到 `Idle`。`enableAutoForeground` 的循环复用同一 `syncOnce()`。

### 3.8 配对、端点与发现

发现与寻址的上层规范见 `../docs/sync-protocol.md` §1 与 `../docs/transfer-protocol.md` §1；本节是 Android 端落地契约。

**配对信息（`SyncSettingsStore`）**

```kotlin
class SyncSettingsStore(context: Context) {
  data class PairedInfo(
    val host: String,          // 最近成功端点（last-known-good）
    val port: Int,
    val macDeviceId: String,
    val key: ByteArray,
    val token: String,
    val myDeviceId: String,
    val deviceName: String,
    val seedHost: String = host,   // 配对初始地址（二维码/手动文本）；缺省 = host
    val seedPort: Int = port,
  )

  /** 配对成功保存：seed = 邀请地址，host/port = 本次实际成功端点；旧调用不传 seed 时 seed = host/port。 */
  fun savePaired(
    host: String, port: Int, macDeviceId: String, key: ByteArray, token: String,
    seedHost: String = host, seedPort: Int = port,
  )

  /** 只更新最近成功端点：校验私网/端口，保留 key/token/seed，加密写回；未配对/非法返回 false。 */
  fun updatePairedEndpoint(host: String, port: Int): Boolean

  /** 清空配对信息；随后触发 onPairingCleared。 */
  fun clearPaired()

  /** clearPaired 之后触发，供 AppGraph 停 TransferServer 与 NSD 广播。 */
  var onPairingCleared: (() -> Unit)?
}
```

- 密文 `sync-pairing.bin`（`SecretBox`）保存 `{seedHost, seedPort, host, port, macDeviceId, keyBase64Url, token, myDeviceId, deviceName}`；**旧版密文缺少 `seedHost/seedPort` 或 seed 非法（非私网/端口越界）时加载回退 `seed = host/port`**（`decodePairedPayload` 校验 key 长度为 32 字节）。`seed` 只在配对成功时写入，`host/port` 只在配对成功或鉴权成功后更新（协议 §1.3/§1.4）。
- `encodePairedPayload` / `decodePairedPayload` 是 `internal` 纯函数（JVM 可测：`PairedPayloadCodecTest`）；写盘经 `SecretBox` 加密，先写密文再更新内存状态。
- `updatePairedEndpoint` 用 `LanDiscovery.normalizeHost` 归一化并校验私网/端口；同一端点直接返回 true 不重复写盘；保留 key/token/seed；非法/未配对/写盘失败返回 false 且不改缓存；不抛异常。
- `clearPaired` 后密文覆写为空、`paired=false`，并在锁外回调 `onPairingCleared`；同步 401、传输 401 与用户解除配对走同一条清理路径（`onPairingCleared` 负责停 `TransferServer` 与 NSD 广播）。

**配对纯函数与邀请**

```kotlin
object Pairing {
  data class Invite(val host: String, val port: Int, val key: ByteArray, val macDeviceId: String)
  fun parse(uri: String): Invite?                       // luma://pair?v=1&host=&port=&key=&mac=
  fun proof(key: ByteArray, deviceId: String, deviceName: String, platform: String): ByteArray
  fun deriveAeadKey(pairingKey: ByteArray, macDeviceId: String, androidDeviceId: String): ByteArray
  /** 只接受回环/RFC1918/链路本地/CGNAT/IPv6 ULA；公网地址拒绝。 */
  fun isLocalHost(host: String): Boolean
}
```

- 二维码/手动文本 **v1 格式不变**：`luma://pair?v=1&host=&port=&key=&mac=`（`v=1` 是邀请 URI schema 版本，与同步 `protocol`、TXT `txtvers` 无关）；Mac 手动文本实际为三行 `host:port` / `key` / `mac=<macDeviceId>`，Android 同时接受整段 `luma://` 链接与三行文本。`mac=` 行必需（用于 `macDeviceId` 派生 AEAD 密钥），历史两行文本无法配对。`host:port` 只是初始回退地址，不是身份。
- 手动文本解析 `parseManualPairingText`（`settings/SettingsScreen.kt`，整合层）：接受整段 `luma://` 链接，或「首行 `host:port` + 第二行 base64url key + 第三行 `mac=<deviceId>`（或 36 位 UUID）」；`host:port` 不支持 IPv6 字面量（二维码/手动文本由 Mac 以 IPv4 生成）。
- `resolvePairingCandidates(invite, endpointResolver)`（`LanDiscovery.kt`）：有 resolver 时按 `invite.macDeviceId` 做 NSD 发现，候选 = 发现端点 → invite 初始地址（去重/校验/≤4）；无 resolver 时只返回 invite 地址（若合法）。
- `pairWithMac(settings, invite, endpointResolver?)`（整合层 `settings/SettingsScreen.kt`）：
  1. 取候选（见上）；无候选返回 `LanDiscovery.noCandidateFailure()`；
  2. 逐候选组装预配对 `PairedInfo`（`token=""`，`host/port = 本次候选`，`seed = invite`），调 `SyncClient(pre, endpoint).pair(...)`；
  3. **仅 `SyncException.Network` 换候选**；403（key 错/过期/限速）、协议过高与其它错误不重试；全部网络失败返回可操作文案；
  4. 成功：`savePaired(host/port = 实际成功端点, seedHost/seedPort = invite)`，返回 `PairResult.Success`；失败返回 `PairResult.Failure`（不改动既有配对信息）。

**SyncClient（可指定端点）**

```kotlin
class SyncClient(
  private val pairing: SyncSettingsStore.PairedInfo,
  private val endpoint: LanEndpoint = LanEndpoint(pairing.host, pairing.port),   // 默认最近成功端点
) {
  suspend fun pair(deviceId: String, deviceName: String, platform: String): PairResult
  suspend fun sync(envelope: SyncEnvelope): SyncEnvelope?   // 加密封包/解包在此层
}
```

- `baseUrl` 由 `LanDiscovery.httpBaseUrl(endpoint.host, endpoint.port)` 拼接（IPv6 字面量加方括号）；`pair`/`sync` 只改变目标 URL，proof、AEAD、AAD 与 401 语义不变。
- 错误映射：`IOException` → `SyncException.Network`；`sync` 的 `401` → `Unauthorized`（`pair` 的非 2xx 含 403/401 → `BadResponse`）；其它非 2xx → `BadResponse`；解密/信封/响应格式异常 → `Crypto` 或 `BadResponse`；`protocol > 1` → `UnsupportedProtocol`。仅 `Network` 可换候选/重试（协议 §1.4）。`SyncException.Network(cause, message?)` 可携带可操作文案；构造时经 `LanLog` 写 logcat（JVM 单测安全降级）。

**发现与寻址（`sync/LanDiscovery.kt`、`sync/NsdMacEndpointDiscovery.kt`、`sync/LanServiceAdvertiser.kt`）**

```kotlin
data class LanEndpoint(val host: String, val port: Int)

interface LanEndpointDiscovery {
  /** 发现 TXT id == macDeviceId 且 role 为 mac/缺省的 Mac 端点；3s 超时/失败返回空表（不抛异常）。 */
  suspend fun discoverMac(macDeviceId: String): List<LanEndpoint>
}

class NsdMacEndpointDiscovery(
  context: Context,
  timeoutMs: Long = LanDiscovery.DISCOVERY_TIMEOUT_MS,   // 默认 3000
) : LanEndpointDiscovery

class LanServiceAdvertiser(context: Context, deviceIdProvider: () -> String) {
  fun start(port: Int): Boolean   // 幂等；非法端口 false；NSD 失败只记日志仍返回 true（不阻断传输）
  fun stop()                      // 幂等
  val isAdvertised: Boolean
}

class LanEndpointResolver(
  discovery: LanEndpointDiscovery? = null,
  cacheTtlMs: Long = 1000L,      // 0 = 不缓存（单测）
) {
  suspend fun discoverMac(macDeviceId: String): List<LanEndpoint>
  suspend fun candidates(macDeviceId: String, lastKnown: LanEndpoint?, seed: LanEndpoint?): List<LanEndpoint>
  suspend fun candidatesFor(paired: SyncSettingsStore.PairedInfo): List<LanEndpoint>
  suspend fun pairingCandidates(invite: Pairing.Invite): List<LanEndpoint>
}

/** 配对候选（有 resolver → 发现 → invite；无 resolver → 仅 invite）。 */
suspend fun resolvePairingCandidates(invite: Pairing.Invite, endpointResolver: LanEndpointResolver?): List<LanEndpoint>
```

- **`LanDiscovery` 纯规则（JVM 可测）**：服务类型统一 `_luma._tcp`（无尾点；Mac `NetServiceBrowser` 浏览用带尾点的 `_luma._tcp.`、域 `local.`）、实例名 `Luma-<deviceId 前 8 位>`、TXT 构造/编码/解析（`txtvers=1`、`v=1`、`proto=1`、`id`、`role`；容忍尾部 NUL；不含端口/密钥）、`matchesMac`、`normalizeHost`、`selectHostAddresses`、`endpointsForService`、`orderCandidates`、`httpBaseUrl`、可操作错误文案。端口由 SRV 携带。
  - **匹配规则**：只校验 TXT `id` 与 `role`（不校验 `txtvers`/`v`/`proto`）；`id` 去空白后与 `pairedMacDeviceId` 精确比较（大小写敏感）；`role` 去空白、转小写后为空/缺省或 `mac` 才接受，`android` 与其它值拒绝。地址必须通过 `Pairing.isLocalHost`；跳过带 `%` 的 scoped IPv6 与回环；排序 IPv4 非链路本地 → IPv6 ULA → IPv4 链路本地 → IPv6 链路本地；每服务最多 2 个端点。
  - **候选校验**：`normalizeHost` 拒绝回环（`127.0.0.0/8`、`::1`）、带 `%` 的 scoped IPv6、公网与非法地址；去首尾空白/方括号、IPv6 小写、`::ffff:a.b.c.d` 归一为 IPv4 后再去重；`orderCandidates` 校验私网/端口（1–65535），发现端点最多 2 个、总数最多 4 个；seed 为回环地址的邀请会被判无候选（`noCandidateFailure`）。
  - **并发与缓存**：`LanEndpointResolver.discoverMac` 用互斥锁保证同一 resolver 同一时刻只开一个 NSD 会话，并带 1 秒短缓存（含空结果，避免连续等满 3 秒；换 Mac 立即失效）；异常/超时降级为空列表。
- **`NsdMacEndpointDiscovery` 生命周期**（`sync/NsdMacEndpointDiscovery.kt`；必须严格清理，避免泄漏、重复回调与迟到回调覆盖）：
  - API 34+（`ServiceInfoCallbackDiscovery`）：`NsdManager.discoverServices("_luma._tcp", PROTOCOL_DNS_SD, listener)`；`onServiceFound` 后对得到的 `NsdServiceInfo` 调 **`registerServiceInfoCallback(NsdServiceInfo, Executor, ServiceInfoCallback)`** 获取解析/更新（compileSdk 36 没有 `DiscoveryRequest` 重载，不要使用）；`onServiceUpdated` 读取 `hostAddresses`（空时回退 `host`）、`port`、`attributes`。**回调 Executor 必须用常驻的 `appContext.mainExecutor`，不能用在 `finally` 里 shutdown 的私有线程池**：NsdManager 在超时/注销后仍可能向该 Executor 投递迟到回调，已终止的 Executor 会在其 ConnectivityThread 上抛 `RejectedExecutionException`（未被捕获会直接崩进程，真机 Android 17 已复现）；回调只做轻量解析/complete，`closed` 标记忽略迟到回调。
  - API 26–33（`SerialResolveDiscovery`）：`discoverServices` + 串行 `resolveService` 队列（`resolveService` 单槽，禁止并发）；仅旧系统在发现/解析期间短暂持有 `MulticastLock`（`CHANGE_WIFI_MULTICAST_STATE`，`setReferenceCounted(false)`，`finally` 释放），新系统不持。
  - 单次发现是 3 秒**总预算**：匹配到 Mac 即提前返回（最多 2 个端点），超时返回已发现部分/空；结束时 `stopServiceDiscovery`、反注册全部 `ServiceInfoCallback`（**不关闭回调 Executor**）；用 `closed` 标记 + 锁忽略超时/停止之后到达的迟到回调；所有 `DiscoveryListener`/`ResolveListener`/`ServiceInfoCallback` 回调经 `guardNsdCallback` 兜底异常（只记日志，不改变发现结果语义）；`SecurityException`/异常降级为空列表；日志统一走 `LanLog`（tag `LumaSync`，JVM 单测安全）；**跨调用并发由 `LanEndpointResolver` 的 Mutex 串行化**（`NsdMacEndpointDiscovery` 自身每次调用新建会话）。
  - 地址：从解析结果取地址列表与 SRV 端口；必须通过 `Pairing.isLocalHost`；优先非链路本地 IPv4；跳过带 `%` 的 scoped IPv6 与回环；`getHostAddresses()` 可能为空或含 scoped IPv6，必须过滤；无可用地址则忽略该服务。
- **`LanServiceAdvertiser`**（`sync/LanServiceAdvertiser.kt`）：`NsdManager.registerService(...)` 注册 `_luma._tcp`（不带尾点），实例名 `Luma-<myDeviceId 前 8 位>`，TXT 同契约，`role=android`，`port = TransferServer.boundPort`；主线程 Handler 串行化状态机（`desiredPort`/`activeListener`/`registered`/`unregistering`），`start`/`stop` 非主线程调用时整体投递主线程；端口变化先注销再注册；`onServiceRegistered`/`onRegistrationFailed` 仅日志（失败不阻断传输）；状态机与 NSD 回调异常统一兜底只记日志（不崩进程）；停止时 `unregisterService`；未配对时不注册。与 `TransferServer` 生命周期绑定（§4.4、§5）。
- 发现信息仅作地址提示、未经认证；所有请求仍走 token + AEAD；候选 host 必须私网校验（协议 §1.2、transfer-protocol §1）。

加密细节严格按协议 §3（HKDF-SHA256、AAD="/v1/sync"、随机 nonce、`{nonce, ciphertext}` base64 信封），由 `AeadEnvelope` 统一实现；传输层复用同一对象，只更换 AAD。

**测试覆盖**：`LanDiscoveryTest`（TXT/匹配/地址/候选/错误文案）、`LanEndpointResolverTest`（候选顺序、去重上限、并发串行与短缓存、配对候选）、`PairedPayloadCodecTest`（seed/last-known round-trip、旧密文与损坏 seed 回退）；`TransferClient` 的 401/端点确认与 `SyncCoordinator` 的候选回退尚无 JVM 单测；端点确认与候选回退/超时恢复已由 Android 17 真机 E2E 覆盖，401 清理仅有代码路径复核（未真机触发撤销）。NSD 真实发现/广告与 `MulticastLock` 只能在真机同 Wi-Fi 验证（Android 模拟器不支持 mDNS）；API 26–33 旧路径需旧设备验证。

## 4. 功能模块边界

四个功能模块只写自己的 `feature/<name>/` 目录 + `res/values*/strings`（命名前缀 `calendar_` / `stocks_` / `twofactor_` / `transfer_`）。**不得**修改核心包与其它功能目录；需要核心 API 变化时先在本文档补契约。每个模块自带：

- 数据模型 + FileStore 持久化 + `SyncableStore` 实现（契约 §3.6）。
- 服务层（网络/算法移植自 Mac 端 `Sources/Luma/*.swift` 对应文件，解析逻辑保持一致）。
- Compose UI：统一使用 `core/ui` 的 ColorOS 风格紧凑 token 与组件（浅/深色两套，禁止模块自建卡片/标题/配色）。页面骨架固定为「标题头 → 单张摘要卡 → 分区标题 → 分组列表卡」，摘要卡已展示的数字不在分区标题重复；文案全部走 `L10n.t` 或 strings 资源，禁止硬编码中文/英文双份。
- 单元测试：可 JVM 化的纯逻辑（解析器、算法、数据变换）必须测；`docs/fixtures/sync` 中与本模块相关的记录构造/应用也要覆盖。

### 4.1 日历（feature/calendar）

移植 `CalendarService.swift` + `CalendarEventStore.swift`：月历（农历角标 `LunarTableLookup`（1900–2100 农历年表，逐日对齐 Mac 的 `Calendar(.chinese)`；不用 `android.icu.util.ChineseCalendar`，ICU 在 2027/2030/2018 等边界年份与 Apple 历法差一天）、节气 2000–2099 系数表、公历/农历/传统节日、2025–2026 法定节假日表）、事件 CRUD（`reminderLead` 分钟枚举与 Mac 一致：0/5/15/30/60/1440）、`AlarmManager` 提醒 + `BroadcastReceiver` + 通知渠道。

**事件 payload / 重复规则（`CalendarModels.kt`，同步协议 §5 `calendar.events`）**

- `LumaCalendarEvent` 字段：`title`、`date`（首次发生，epoch 秒）、`reminderLead`（null=不提醒）、`createdAt`、可选 `recurrence: CalendarRecurrence?`（`daily`/`weekly`/`monthly`/`yearly`；null=不重复）。`EventCodec.buildPayload` 在 `recurrence == null` 时**省略**该字段（与 Mac `encodeIfPresent` 一致），非空时写小写字符串；`eventFromPayload` 对缺省/未知/非字符串取值按 null 读取（前向兼容，不丢弃整条事件）。`EventFileCodec`、`buildRecord`、`applyRecords` 与旧 `events.json` 全部保留/兼容该字段；更新事件时传 `recurrence = null` 表示清除重复规则。
- `CalendarRecurrenceExpander`（纯函数，JVM 可测）展开规则：从 `date` 当天起只向未来展开、不设结束日期；发生时刻沿用 `date` 的本地时/分/秒；`daily` 每天；`weekly` 每 7 天同一星期；`monthly` 每月同一日（当月无该日则跳过，如 1/31 → 3/31，不补 2/28）；`yearly` 每年同月同日（2/29 仅闰年）。非重复事件仅首次发生日命中一次。产物 `CalendarOccurrence(event, dateMillis)`；`occurrencesByDay(events, rangeStart, rangeEnd)` 返回按天聚合的发生（key=当天 0 点毫秒，升序），日/周/月任意区间均可用。
- `CalendarEventStore` 查询：`occurrencesOn(dayMillis)`（含重复展开，按发生时刻升序；`eventsOn` 为其事件投影，旧调用兼容）、`occurrenceCountsByDay(start, end)`。`CalendarScreen` 的**月视图圆点计数**（当前可见网格区间）与**选中日事件列表**均走展开结果；事件行显示时间/提醒/重复标签；编辑器增加「重复」下拉（不重复/每天/每周/每月/每年），重复事件按整个系列编辑与删除（删除确认与编辑器提示说明系列语义）。
- **提醒**：每个事件仍只有一条 AlarmManager 排期（`PendingIntent` requestCode = eventId），重复事件按首次发生 `date` 排期一次，后续发生不重复提醒；这是当前单事件闹钟模型的已知限制（编辑器/删除文案同步提示）。
- 单测：`CalendarRecurrenceTest` 覆盖编解码 round-trip、缺省省略、未知/畸形取值前向兼容、旧 `events.json`、四种重复规则（含 1/31 月度跳过、2/29 闰年）、本地时/分保持、日列表跨事件按发生时刻排序、月视图计数与商店 `occurrencesOn`/`eventsOn`、同步 payload 保留、提醒只排一次；既有 `CalendarDataTest`/`CalendarEventStoreTest` 保持通过。

### 4.2 股票（feature/stocks）

移植 `StockService.swift`：代码解析器（SS/SZ/HK/US）、自选列表、行情（eastmoney 延迟行情 + 腾讯 K 线 + 新.sinajs 兜底）、`StockChartService` 多周期走势、红涨绿跌主题与数据源偏好同步；走势图用 Compose Canvas。同步的 watchlist 记录字段：`providerCode/name/marketName/currency`。

### 4.3 两步验证（feature/twofactor）

移植 `TwoFactorService.swift`：RFC 6238 TOTP（SHA-1/256/512、4–10 位、1–600 秒）、Base32、otpauth:// 解析（迁移码与 HOTP 明确报错）、账户 CRUD；密钥经 `SecretBox` 加密落盘；CameraX + zxing 扫码页；复制即剪贴板。账户记录字段与 Mac 一致；密钥 dataset 遵守 §3.6 的 eligible 开关。

### 4.4 文件传输（feature/transfer）

移植 `TransferService.swift` + `TransferPluginView.swift`：`TransferClient`（发送到 Mac）、`TransferServer`（进程存活且已配对期间的接收服务，`ServerSocket(0)` 随机端口）、`TransferSessionTable`（announce/chunk/finish 状态机，JVM 可测）、`TransferStore`（本地记录 + 接收开关）、`TransferNaming`/`TransferDigest` 纯函数。协议见 `docs/transfer-protocol.md`；接收目录为 `filesDir/received`，不申请存储权限。传输监听同样只接受局域网/回环对端。

- **`TransferServer` 的 NSD 广告**：`start()` 监听成功后，若已配对，则通过 `LanServiceAdvertiser` 注册 `_luma._tcp`（实例名 `Luma-<myDeviceId 前 8 位>`、TXT `txtvers=1`/`v=1`/`proto=1`/`id=<myDeviceId>`/`role=android`、**SRV 端口 = `boundPort`**）；`stop()` 注销广告并停止监听/作废会话；广告注册失败只记日志，不阻断接收服务。未配对时不注册。配对成功/`AppGraph` 启动时（已配对）启动服务并广告；配对清理（401/解除配对）经 `onPairingCleared` 停止服务并注销广告。同步信封仍上报 `transferPort = boundPort`（兼容旧 Mac 与回退）。`start()`/`stop()` 的广告请求在同一把锁内串行；`acceptLoop` 对 `stop()` 竞态导致的 `RejectedExecutionException` 关闭该连接并继续接受（不让异常终止 accept 线程/崩进程）。
- **`TransferClient` 的候选回退与 401（Android → Mac）**：

  ```kotlin
  class TransferClient(
    paired: SyncSettingsStore.PairedInfo,
    endpointResolver: LanEndpointResolver? = null,
    onEndpointConfirmed: ((LanEndpoint) -> Unit)? = null,  // announce 回包 AEAD 验证通过 → 更新 last-known-good
    onUnauthorized: (() -> Unit)? = null,                  // 任一阶段 401 → 清配对（只回调一次）
  )
  ```

  发送前用 `endpointResolver.candidatesFor(paired)`（发现 → 最近成功 → 初始地址；无 resolver 时后两者）；**仅 `announce` 阶段**因网络错误（`IOException`）切换候选；`announce` 回包通过 AEAD 验证后固定端点（无论 `accepted` 与否，均证明对端持有密钥且 token 有效，回调 `onEndpointConfirmed` 更新最近成功端点），`chunk`/`finish` 中途失败不换地址重试；401 在任意阶段不换候选、不重试，回调 `onUnauthorized`（`TransferScreen` 里 `settings.clearPaired()` → `onPairingCleared` 停服务/广告），返回需重新配对的失败；被拒（`accepted=false`）、校验失败、响应异常不换候选。
- 传输监听/发送均只面向私网/回环地址；候选 host 经 `Pairing.isLocalHost` 校验；TXT 广告不含密钥/token/proof。
- **系统分享入口（Android → Mac，`SharePayload.kt` + `MainActivity` + `TransferScreen`）**：
  - `AndroidManifest.xml` 给 `MainActivity`（`singleTop`）加 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`（`mimeType="*/*"`、`DEFAULT`）两个 intent-filter；不新增权限。`content://` 由分享方临时读授权，`ContentResolver.openInputStream` 读取。
  - 纯解析 `ShareIntentParser`（JVM 可测）：文本取 `EXTRA_TEXT`（空白/缺省时回退 `ClipData` 文本），主题取 `EXTRA_SUBJECT`（去空白）；`EXTRA_STREAM` 单 Uri 或多 Uri 与 `ClipData` URI 合并、保序去重；`mimeType` 为通配类型时视为未指定；空内容返回 null。`SharePayload.composedText()` 在同时有主题与正文时发送 `"主题\n\n正文"`，只有主题时发送主题；`itemCount` = 文本 1 项 + 文件 URI 数。
  - Android 适配层 `ShareIntentReader` 从 `Intent` 读上述字段（兼容 `EXTRA_STREAM` 为 `Uri`/`Iterable`/数组、`ClipData` 纯文本兜底），生成 `PendingShare(id, payload)`（`@Serializable`，Activity 在 `onSaveInstanceState` 保存、重建时恢复，避免旋转/进程回收重复发送）。
  - `MainActivity` 持有 `pendingShares`（Activity 级 `SnapshotStateList`）：`onCreate`（无 saved state 时）与 `onNewIntent` 解析分享并切到传输页（复用 `openTransferSignal`）；`TransferScreen` 接收 `pendingShares/onShareConsumed/onOpenSettings`，每次只处理队首一条，入队成功后回调 `onShareConsumed` 移除，避免并发改列表导致重复入队。
  - 发送复用现有 `enqueueSend`/`TransferClient`：文本走 `sendText`；文件先经 `ShareFileStaging` 以 64 KiB 缓冲流式复制到 `cacheDir/share-incoming/`（累计超 4 GiB 中止、失败清理半成品，文案 `transfer_share_unreadable`/`transfer_share_too_large`），再以本地文件作为 `openStream` 发送，发送结束（成功/失败）删除缓存副本；复制失败记为失败队列项 + `TransferRecord(status=failed)`，不静默。
  - **未配对**：内容保留在 `pendingShares` 不发送；传输页显示「有 N 项分享内容等待发送」卡与「去配对」按钮（`onOpenSettings` 切到设置页）；配对完成回到传输页后 `LaunchedEffect` 自动发送并消费队列。分享内容不持久化到磁盘（进程被杀即丢弃；已入队发送的队列/记录行为与手动发送一致）。
  - 测试：`SharePayloadTest` 覆盖文本/主题/多文件/ClipData 兜底/去重/空内容/MIME 选择/文件名兜底/序列化 round-trip；真机分享面板与 `content://` 运行时授权需真机验证（JVM 单测不覆盖 `ContentResolver`/`Intent` 适配层）。

## 5. 整合层

- **`AppGraph`（依赖装配）**：
  - 创建 `lanEndpointResolver = LanEndpointResolver(NsdMacEndpointDiscovery(context))`，注入 `SyncCoordinator(endpointResolver = lanEndpointResolver)`；创建 `TransferServer(context, settings, transferStore)`（其内部创建 `LanServiceAdvertiser(context) { settings.myDeviceId }`）。
  - 接线 `settings.onPairingCleared = { transferServer.stop() }`：清配对（401 或用户解除）→ 停监听并注销 `_luma._tcp` 广告。
  - 启动：若 `settings.paired != null` 则 `transferServer.start()`（进程启动即监听并广播 `role=android`，Mac 可发现）；未配对不启动、不广播。`transferPortProvider = { if (transferServer.isRunning) transferServer.port else null }`。
  - `lanEndpointResolver` 透传给 `SettingsScreen` / `PairingScanScreen` / `TransferScreen`。
- **`MainActivity`**：单 Activity + 底部悬浮胶囊导航四页（日历 / 股票 / 两步验证 / 传输）+ 设置整页 + 配对扫码整页；二级页（详情/编辑/扫码）隐藏大标题与底部导航，由页面自带返回钮；不单独设 `HomeScreen`，v1 不做四宫格首页。
  - 配对成功链路 `handlePaired()`：`transferServer.start()`（注册广告）→ 立即 `syncOnce()`（信封带 `transferPort`，此时发现端点与同步缓存都可用）。
  - 前台自动同步：`ON_START` 调 `enableAutoForeground(autoSyncEnabled)` 并触发 `syncOnce()`；重叠触发由协调器的单飞保护串行化；失败静默、状态在设置页可见。
  - 401：同步路径由协调器清配对、传输路径由 `TransferClient.onUnauthorized` 清配对 → 均触发 `onPairingCleared` 停传输服务/广告 → 设置页/传输页回到未配对状态并展示失败原因。
  - 传输通知点击：`PendingIntent` 带 `EXTRA_OPEN_TRANSFER`，`MainActivity` 收到后切到传输页。
  - 系统分享：`ACTION_SEND`/`ACTION_SEND_MULTIPLE` 进入后解析为 `PendingShare` 加入 Activity 级 `pendingShares` 并切到传输页；`onNewIntent` 在 Activity 存活时同样处理；重建时从 `savedInstanceState` 恢复待发送队列（不再解析原 Intent）。`onShareConsumed` 从队列移除已入队项。
  - 快捷设置磁贴未配对：带着 `EXTRA_OPEN_SETTINGS` 打开 `MainActivity`，收到后直接切到设置页（`openSettingsSignal`）。
- **`SyncTileService`**（`SyncTileService.kt` + manifest service `BIND_QUICK_SETTINGS_TILE`/`QS_TILE` + `drawable/ic_qs_sync.xml` + `values/strings.xml`/`values-en/strings.xml` 的 `qs_*` 文案）：点按调用 `AppGraph.syncCoordinator.syncOnce()`（与前台/手动同步共用单飞保护）；监听期间收集 `SyncCoordinator.state` 更新磁贴：运行中 `STATE_ACTIVE`+「正在同步…」、成功 `STATE_INACTIVE`+「已同步」+上次同步时刻、失败 `STATE_INACTIVE`+「同步失败」+错误原因（`subtitle` 与无障碍描述）、未配对 `STATE_UNAVAILABLE`+点按打开设置页、空闲显示 `Luma 同步`+已配对端点。`onStopListening`/`onDestroy` 取消收集协程，不泄漏。
- **`SettingsScreen` / `PairingScanScreen`**：局域网同步（配对/状态/手动同步/撤销）；调用 `pairWithMac(settings, invite, endpointResolver)`（扫码与手动粘贴共用同一路径）；`parseManualPairingText` 接受整段 `luma://` 链接与 Mac 三行手动文本（`host:port` / key / `mac=`，也兼容第三行为 36 位 UUID）；配对成功保存 `seed = 邀请地址`、`host/port = 实际成功端点`；解除配对调用 `clearPaired()` 触发统一清理；401 后展示重新配对提示（失败原因来自协调器/传输结果）。两步验证密钥同步开关、版本与同步内容说明不变。
  - **连接诊断卡**（已配对/未配对均展示）：已配对时显示最近成功端点 `host:port`、配对初始地址 `seedHost:seedPort`、上次同步时间/状态；`SyncState.Error` 时在诊断卡展示错误原因与「重试同步」按钮（`syncOnce()`）；始终展示 OEM 联网权限与 macOS 本地网络排障指引，并提供「打开应用设置」跳系统应用详情页。第一张状态卡保留状态胶囊/同步/解除配对；错误文案集中在诊断卡（不再重复显示）。
- **`TransferScreen`**：接收开关/状态基于 `TransferServer`；配对后启动服务（幂等，`LaunchedEffect(pairing != null)` 与 `handlePaired` 双保险），未配对不启动；用 `pairingEpoch` 在端点确认/401 后重读 `settings.paired`，失败原因 `lastSendError` 在回到未配对卡时仍展示；发送时用 `endpointResolver` 构造 `TransferClient(paired, endpointResolver, onEndpointConfirmed, onUnauthorized)`；`onEndpointConfirmed` → `settings.updatePairedEndpoint`；`onUnauthorized` → `settings.clearPaired()`；发送失败（含 401、全部候选网络失败、被拒、校验失败）在队列与传输记录中明确展示，不静默；24h TTL 仅 Mac 侧提示，不拦截发送。
  - 分享队列：`pendingShares` 非空且未配对时显示待发送卡（N 项 + 提示 + 「去配对」）；已配对时 `LaunchedEffect(pairing != null, nextShare?.id)` 处理队首一条（`enqueueShare`：文本走 `sendText`，文件经 `ShareFileStaging` 复制到 cache 后 `sendFile`，发送结束删除缓存），成功后 `onShareConsumed` 移除；文件准备失败进入失败队列与传输记录。现有手动选文件/发文本/记录打开分享行为不变。

**测试**：`./gradlew test`（`JAVA_HOME` = JDK 21，本机 `local.properties` 指向 Android SDK）。本次新增 `feature/calendar/CalendarRecurrenceTest` 与 `feature/transfer/SharePayloadTest`；全部 JVM 单测（含既有同步/传输/日历/股票/2FA/发现）通过。真机/模拟器端的系统分享面板、`content://` 授权、快捷设置磁贴与 OEM 联网权限界面无法由 JVM 单测覆盖，需在真机验证。
