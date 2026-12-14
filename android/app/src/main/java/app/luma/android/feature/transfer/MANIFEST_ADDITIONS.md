# Transfer 模块 → 整合代理：manifest 与 res/xml 追加项

本模块的 `AndroidManifest.xml` / `res/xml` 追加项已并入主工程；以下条目保留作为接线说明。
（`POST_NOTIFICATIONS` 权限已由日历模块申明，无需重复。）

## AndroidManifest.xml（`<application>` 内追加）

```xml
<!-- 文件传输：把 filesDir/received/ 下的收到的文件以 content:// 打开/分享 -->
<provider
    android:name="androidx.core.content.FileProvider"
    android:authorities="app.luma.android.transfer.files"
    android:exported="false"
    android:grantUriPermissions="true">
    <meta-data
        android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/transfer_file_paths" />
</provider>
```

## res/xml/transfer_file_paths.xml（新建）

```xml
<?xml version="1.0" encoding="utf-8"?>
<paths>
    <!-- TransferStore.receivedDirectory = filesDir/received/ -->
    <files-path name="received" path="received/" />
</paths>
```

## AndroidManifest.xml（`MainActivity` 内追加系统分享目标）

```xml
<!-- 系统分享目标：文本与文件（单/多文件）分享到 Luma → 传输页发送到已配对 Mac。
     content:// URI 经临时读授权由 ContentResolver 流式复制到 cache 后发送。 -->
<intent-filter>
    <action android:name="android.intent.action.SEND" />
    <category android:name="android.intent.category.DEFAULT" />
    <data android:mimeType="*/*" />
</intent-filter>
<intent-filter>
    <action android:name="android.intent.action.SEND_MULTIPLE" />
    <category android:name="android.intent.category.DEFAULT" />
    <data android:mimeType="*/*" />
</intent-filter>
```

- 不新增 `uses-permission`：`content://` 由分享方授予临时读权限（`FLAG_GRANT_READ_URI_PERMISSION`），
  `ShareFileStaging` 在授权有效期内流式复制到 `cacheDir/share-incoming/`（应用私有缓存，无需存储权限），
  发送结束删除副本；`file://` 同样按流复制。
- 分享内容由 `MainActivity` 的 `pendingShares` 持有：未配对时保留并显示待发送卡（「去配对」进设置页），
  配对后 `TransferScreen` 自动入队发送；仅内存保存（进程被杀丢弃），不写 `filesDir`。
- 相关代码：`SharePayload.kt`（`ShareIntentParser`/`ShareIntentReader`/`ShareFileStaging`）、
  `MainActivity.kt`、`TransferScreen.kt`；纯解析单测 `SharePayloadTest`。

## AppGraph 接线参考

```kotlin
// feature/transfer
val transferStore = TransferStore(context)
val transferServer = TransferServer(context, settings, transferStore)
val syncCoordinator = SyncCoordinator(
    context = context,
    stores = listOf(/* … */),
    settings = settings,
    transferPortProvider = { if (transferServer.isRunning) transferServer.port else null },
)
```

- `TransferScreen(settings = settings, server = transferServer, store = transferStore,
  pendingShares = pendingShares, onShareConsumed = …, onOpenSettings = …)`
  挂到第 4 个 tab（传输）；进入页面且已配对时会自动 `transferServer.start()`（幂等，
  与 AppGraph 提前启动不冲突）。
- 建议底部导航第 4 项：图标 `Icons.Filled.Share`，文案 `transfer_title`。
- `TransferServer.port` 为 `ServerSocket(0)` 系统分配的监听端口；未监听时为 0，
  未监听时同步信封的 `transferPort` 应传 `null`（Mac 端按协议 §1 前向兼容忽略）。
