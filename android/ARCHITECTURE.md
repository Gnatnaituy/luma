# Android 端架构契约

本文是 Android 端各模块的**实现契约**。骨架/核心/同步层先落地，四个功能模块并行开发时以本文签名为准，不得私自改动核心包的公开 API；发现契约本身有问题，先在本文档修正并同步所有受影响模块。

上层规范：`../docs/sync-protocol.md`（同步协议 v1，两端共同遵守，含 fixtures 一致性测试要求）。

## 1. 工程与技术栈

- 单模块 `:app`，Gradle Kotlin DSL + version catalog（`gradle/libs.versions.toml`）。
- Kotlin 2.0.x、AGP 8.x、JDK 21 工具链、`compileSdk = 36`、`minSdk = 26`、`targetSdk = 36`。
- 依赖（仅这些，禁止引入其它第三方库）：Compose BOM + Material 3 + activity-compose + navigation-compose + lifecycle-runtime-compose、OkHttp 4.12.x、kotlinx-serialization-json 1.7.x、zxing:core 3.5.x、CameraX（camera-camera2 + camera-lifecycle + camera-view，仅扫码页用）。
- 不使用：Room、Hilt/Koin、DataStore、WorkManager、ML Kit、Retrofit、Coil。
- `androidx.compose` 编译器走 Kotlin 2.0 的 compose-compiler Gradle 插件（`org.jetbrains.kotlin.plugin.compose`）。

## 2. 包结构与所有权

```
app/src/main/java/app/luma/android/
├── LumaApp.kt                    # Application；创建 AppGraph
├── MainActivity.kt                # 单 Activity + Compose 导航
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
│   ├── SyncClient.kt             # 骨架层：OkHttp /v1/sync 调用
│   ├── AeadEnvelope.kt           # 骨架层：同步/传输共用的 AES-GCM 信封
│   ├── SyncCoordinator.kt        # 骨架层：建信封、应用合并、时机调度
│   └── SyncSettingsStore.kt      # 骨架层：配对信息（SecretBox 加密存储）
├── feature/
│   ├── calendar/                 # 日历功能模块
│   ├── stocks/                   # 股票功能模块
│   ├── twofactor/                # 两步验证功能模块
│   └── transfer/                 # 文件传输功能模块
└── settings/SettingsScreen.kt    # 整合层（设置 + 配对扫码）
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

### 3.8 配对与网络

```kotlin
object Pairing {
  data class Invite(val host: String, val port: Int, val key: ByteArray, val macDeviceId: String)
  fun parse(uri: String): Invite?                       // luma://pair?v=1&host=&port=&key=&mac=
  fun proof(key: ByteArray, deviceId: String, deviceName: String, platform: String): ByteArray
  fun deriveAeadKey(pairingKey: ByteArray, macDeviceId: String, androidDeviceId: String): ByteArray
  /** 只接受回环/RFC1918/链路本地/CGNAT/IPv6 ULA；公网地址拒绝。 */
  fun isLocalHost(host: String): Boolean
}

class SyncClient(pairing: SyncSettingsStore.PairedInfo) {
  suspend fun pair(deviceId: String, deviceName: String, platform: String): PairResult
  suspend fun sync(envelope: SyncEnvelope): SyncEnvelope?   // 加密封包/解包在此层
}
```

加密细节严格按协议 §3（HKDF-SHA256、AAD="/v1/sync"、随机 nonce、`{nonce, ciphertext}` base64 信封），由 `AeadEnvelope` 统一实现；传输层复用同一对象，只更换 AAD。

## 4. 功能模块边界

四个功能模块只写自己的 `feature/<name>/` 目录 + `res/values*/strings`（命名前缀 `calendar_` / `stocks_` / `twofactor_` / `transfer_`）。**不得**修改核心包与其它功能目录；需要核心 API 变化时先在本文档补契约。每个模块自带：

- 数据模型 + FileStore 持久化 + `SyncableStore` 实现（契约 §3.6）。
- 服务层（网络/算法移植自 Mac 端 `Sources/Luma/*.swift` 对应文件，解析逻辑保持一致）。
- Compose UI：统一使用 `core/ui` 的 ColorOS 风格紧凑 token 与组件（浅/深色两套，禁止模块自建卡片/标题/配色）。页面骨架固定为「标题头 → 单张摘要卡 → 分区标题 → 分组列表卡」，摘要卡已展示的数字不在分区标题重复；文案全部走 `L10n.t` 或 strings 资源，禁止硬编码中文/英文双份。
- 单元测试：可 JVM 化的纯逻辑（解析器、算法、数据变换）必须测；`docs/fixtures/sync` 中与本模块相关的记录构造/应用也要覆盖。

### 4.1 日历（feature/calendar）

移植 `CalendarService.swift` + `CalendarEventStore.swift`：月历（农历角标 `android.icu.util.ChineseCalendar`、节气 2000–2099 系数表、公历/农历/传统节日、2025–2026 法定节假日表）、事件 CRUD（`reminderLead` 分钟枚举与 Mac 一致：0/5/15/30/60/1440）、`AlarmManager` 提醒 + `BroadcastReceiver` + 通知渠道。事件 JSON 字段与 Mac 完全一致（`title/date/reminderLead/createdAt`）。

### 4.2 股票（feature/stocks）

移植 `StockService.swift`：代码解析器（SS/SZ/HK/US）、自选列表、行情（eastmoney 延迟行情 + 腾讯 K 线 + 新.sinajs 兜底）、`StockChartService` 多周期走势、红涨绿跌主题与数据源偏好同步；走势图用 Compose Canvas。同步的 watchlist 记录字段：`providerCode/name/marketName/currency`。

### 4.3 两步验证（feature/twofactor）

移植 `TwoFactorService.swift`：RFC 6238 TOTP（SHA-1/256/512、4–10 位、1–600 秒）、Base32、otpauth:// 解析（迁移码与 HOTP 明确报错）、账户 CRUD；密钥经 `SecretBox` 加密落盘；CameraX + zxing 扫码页；复制即剪贴板。账户记录字段与 Mac 一致；密钥 dataset 遵守 §3.6 的 eligible 开关。

### 4.4 文件传输（feature/transfer）

移植 `TransferService.swift` + `TransferPluginView.swift`：`TransferClient`（发送到 Mac）、`TransferServer`（进程存活期间的接收服务，`ServerSocket(0)` 随机端口）、`TransferSessionTable`（announce/chunk/finish 状态机，JVM 可测）、`TransferStore`（本地记录 + 接收开关）、`TransferNaming`/`TransferDigest` 纯函数。协议见 `docs/transfer-protocol.md`；接收目录为 `filesDir/received`，不申请存储权限。传输监听同样只接受局域网/回环对端。

## 5. 整合层

- `MainActivity`：单 Activity + 底部悬浮胶囊导航四页（日历 / 股票 / 两步验证 / 传输）+ 设置整页 + 配对扫码整页；二级页（详情/编辑/扫码）隐藏大标题与底部导航，由页面自带返回钮；不单独设 `HomeScreen`，v1 不做四宫格首页。
- `SettingsScreen`：局域网同步（配对/状态/手动同步/撤销）、两步验证密钥同步开关、版本与同步内容说明。
- 前台自动同步：`MainActivity` 在 `ON_START` 调 `syncOnce()`；失败静默、状态在设置页可见。
- 传输通知点击：`PendingIntent` 带 `EXTRA_OPEN_TRANSFER`，`MainActivity` 收到后切到传输页。
