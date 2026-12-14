# 整合层 → 整合代理：manifest / res 追加项（系统分享 + 快捷设置磁贴）

以下条目已并入 `android/app/src/main/AndroidManifest.xml` 与 `res/`；保留作为接线说明。
文件传输模块相关的分享入口说明见 `feature/transfer/MANIFEST_ADDITIONS.md`。

## 1. 快捷设置磁贴（SyncTileService）

`AndroidManifest.xml`（`<application>` 内追加）：

```xml
<!-- 快捷设置磁贴：点按触发一次同步，磁贴显示运行中/成功/失败/未配对状态。
     BIND_QUICK_SETTINGS_TILE 为签名级权限，由系统绑定；QS_TILE action 让系统发现磁贴。 -->
<service
    android:name=".SyncTileService"
    android:exported="true"
    android:icon="@drawable/ic_qs_sync"
    android:label="@string/qs_sync_label"
    android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
    <intent-filter>
        <action android:name="android.service.quicksettings.action.QS_TILE" />
    </intent-filter>
</service>
```

- **权限**：`android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"` 是清单里的权限声明
  （签名级，系统用来绑定 TileService；第三方应用无法启动该 service）。**不需要** `<uses-permission>`，
  也不新增其它权限。
- **action**：`android.service.quicksettings.action.QS_TILE` 供系统发现磁贴；`exported="true"` 是
  系统绑定 service 所需。
- 磁贴状态与文案：`SyncTileService` 收集 `AppGraph.syncCoordinator.state`，点按调用 `syncOnce()`；
  运行中 `STATE_ACTIVE`、成功 `STATE_INACTIVE`、失败 `STATE_INACTIVE`（副标题与无障碍描述带错误原因）、
  未配对 `STATE_UNAVAILABLE`（点按打开 `MainActivity` 并带 `EXTRA_OPEN_SETTINGS` 直达设置页）。

## 2. 新增资源

### `res/drawable/ic_qs_sync.xml`

24dp 白色 Material「sync」双箭头矢量图（磁贴图标；系统负责着色/裁切）。

### `res/values/strings.xml` 与 `res/values-en/strings.xml`

整合层通用文案（默认中文 + 英文）：`qs_sync_label`、`qs_sync_running`、`qs_sync_running_hint`、
`qs_sync_ok`、`qs_sync_ok_hint`、`qs_sync_error`、`qs_sync_unpaired`、`qs_sync_unpaired_hint`、
`qs_sync_idle_hint`。

## 3. 系统分享目标

`MainActivity` 的 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` intent-filter（`SEND` 文本与文件）、
`EXTRA_OPEN_SETTINGS` extra 与 `pendingShares` 接线说明见
`feature/transfer/MANIFEST_ADDITIONS.md`；`EXTRA_OPEN_SETTINGS` 是应用内部 extra（不导出额外组件），
由 `SyncTileService` 在未配对时通过 `PendingIntent` 传入。
