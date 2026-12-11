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

- `TransferScreen(settings = settings, server = transferServer, store = transferStore)`
  挂到第 4 个 tab（传输）；进入页面且已配对时会自动 `transferServer.start()`（幂等，
  与 AppGraph 提前启动不冲突）。
- 建议底部导航第 4 项：图标 `Icons.Filled.Share`，文案 `transfer_title`。
- `TransferServer.port` 为 `ServerSocket(0)` 系统分配的监听端口；未监听时为 0，
  未监听时同步信封的 `transferPort` 应传 `null`（Mac 端按协议 §1 前向兼容忽略）。
