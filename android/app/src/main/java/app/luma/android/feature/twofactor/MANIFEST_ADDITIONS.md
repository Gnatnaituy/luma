# feature/twofactor 整合需求（MANIFEST_ADDITIONS）

本文件由 twofactor 模块代理维护。**整合代理**负责把以下内容并入工程；模块本身不改
`AndroidManifest.xml`、`AppGraph` 与任何骨架文件。

## 1. Manifest 权限（相机）

扫码页（`ScanScreen.kt` 的 `TwoFactorScanScreen`）使用 CameraX + zxing，需要相机权限。
在 `android/app/src/main/AndroidManifest.xml` 的 manifest 根节点内追加：

```xml
<uses-permission android:name="android.permission.CAMERA" />

<!-- 可选：粘贴入口是相机的完整兜底，相机不作为硬性要求 -->
<uses-feature
    android:name="android.hardware.camera"
    android:required="false" />
```

- 运行时权限由 `TwoFactorScanScreen` 自行发起（`ActivityResultContracts.RequestPermission`）；
  被拒时自动回落到「手动粘贴 otpauth 链接」入口，无需额外接线。
- 不需要任何其它新权限；网络权限（INTERNET）已在骨架 manifest 中。

## 2. AppGraph / SyncCoordinator 接线

本模块提供**两个** `SyncableStore`（契约 §3.6），公开构造如下：

```kotlin
// 1) 账户数据集（datasetKey = "twofactor.accounts"，eligibleForEnvelope 恒 true）
class TwoFactorStore(context: Context, secretSync: TwoFactorSecretStore? = null) : SyncableStore
//    纯逻辑构造（JVM 测试用）：
//    TwoFactorStore(io: TwoFactorAccountsIO, secrets: TwoFactorSecretStoring,
//                   secretSync: TwoFactorSecretStore? = null, now: () -> Double)

// 2) 密钥数据集（datasetKey = "twofactor.secrets"）
//    eligibleForEnvelope() 返回本地「同步密钥」开关值（twofactor-sync-prefs.json
//    的 syncSecretsEnabled 字段，默认 false）；applyRecords 同样检查开关，关闭即忽略。
class TwoFactorSecretStore(context: Context) : SyncableStore
//    纯逻辑构造（JVM 测试用）：
//    TwoFactorSecretStore(prefs: TwoFactorPrefsStore, table: TwoFactorSecretStoring)
```

推荐接线（两个店必须共享同一密钥表与同一份偏好）：

```kotlin
val twofactorSecretStore = TwoFactorSecretStore(context)          // 密钥数据集店
val twofactorStore = TwoFactorStore(context, twofactorSecretStore) // 账户数据集店，共享密钥表
```

- `AppGraph` 已把 `twofactorStore` 与 `twofactorSecretStore` 同时注入
  `SyncCoordinator.stores`。
- 两店的 `onMutation` 写戳由 `SyncCoordinator` 启动时自动注入；模块内已保证：
  增/删/改后回调（duplicate/failed 不回调）、密钥写戳只在开关打开时转发（协议 §5）。
- 密钥同步开关只有一份：`TwoFactorSecretStore.syncSecretsEnabled`（`twofactor-sync-prefs.json`）。
  `SyncCoordinator.applyMerged` 不再做第二层过滤，`applyRecords` 在开关关闭时静默忽略。

## 3. 模块落盘文件（均在 `filesDir/luma/`）

| 文件 | 内容 | 加密 |
| --- | --- | --- |
| `twofactor-accounts.json` | 账户元数据列表（`TwoFactorAccount`） | 否 |
| `twofactor-secrets.bin` | `{账户 UUID 小写: Base32 密钥}` 整表 | 是（`SecretBox`，Keystore AES-256-GCM） |
| `twofactor-sync-prefs.json` | `{syncSecretsEnabled: Boolean=false, hidesCodes: Boolean=false}` | 否 |

## 4. UI 挂载

- 列表页：`TwoFactorScreen(store: TwoFactorStore, prefs: TwoFactorPrefsStore)`——
  已内置添加（扫码 / 手动 / 粘贴链接）、编辑、删除确认与「隐藏验证码」开关；
  扫码页作为页内覆盖层自行管理，也可单独把 `TwoFactorScanScreen(onPayload, onCancel)`
  挂成路由。
- 主题沿用 `LumaTheme`；文案全部走 `res/values{,-en}/twofactor_strings.xml`
  （`twofactor_` 前缀，values 为中文、values-en 为英文）与 `L10n.t`
  （解析错误、导入汇总等纯 Kotlin 层文案）。
  注意：并行开发中 `res/values/strings.xml` 被股票模块占用，本模块字符串独立放在
  `twofactor_strings.xml`，整合时无需合并。

## 5. 验收

- `./gradlew :app:compileDebugKotlin`
- `./gradlew :app:testDebugUnitTest --tests "app.luma.android.feature.twofactor.*"`
  （TotpTest / Base32Test / OtpAuthParserTest / TwoFactorStoreTest）
