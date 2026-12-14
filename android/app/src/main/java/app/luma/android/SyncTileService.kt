package app.luma.android

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.luma.android.sync.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 快捷设置磁贴：点按触发一次同步（[app.luma.android.sync.SyncCoordinator.syncOnce]），
 * 并反映同步状态（见 [updateTile]）。
 *
 * - 运行中：`STATE_ACTIVE` + 「正在同步…」；
 * - 成功：`STATE_INACTIVE` + 「已同步」+ 上次同步时刻；
 * - 失败：`STATE_INACTIVE` + 「同步失败」+ 错误原因（副标题与无障碍描述）；
 * - 未配对：`STATE_UNAVAILABLE` + 点按打开 Luma 设置页完成配对；
 * - 空闲：`STATE_INACTIVE` + 「Luma 同步」+ 已配对端点（无端点时提示点按同步）。
 *
 * 监听期间收集 `SyncCoordinator.state`（主线程），同步由协调器单飞保护与前台同步不重复发请求。
 */
class SyncTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private val graph: AppGraph get() = (application as LumaApp).graph

    override fun onStartListening() {
        super.onStartListening()
        stateJob?.cancel()
        updateTile(graph.syncCoordinator.state.value)
        stateJob = scope.launch {
            graph.syncCoordinator.state.collect { state -> updateTile(state) }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val graph = graph
        if (graph.settings.paired == null) {
            updateTile(SyncState.Unpaired)
            openApp(openSettings = true)
            return
        }
        // 立即给点按反馈；随后由 state 收集器与 syncOnce 的最终状态刷新。
        updateTile(SyncState.Running)
        scope.launch {
            graph.syncCoordinator.syncOnce()
            updateTile(graph.syncCoordinator.state.value)
        }
    }

    private fun updateTile(state: SyncState) {
        val tile = qsTile ?: return
        val label = when (state) {
            SyncState.Running -> getString(R.string.qs_sync_running)
            is SyncState.Ok -> getString(R.string.qs_sync_ok)
            is SyncState.Error -> getString(R.string.qs_sync_error)
            SyncState.Unpaired -> getString(R.string.qs_sync_unpaired)
            SyncState.Idle -> getString(R.string.qs_sync_label)
        }
        val detail = when (state) {
            SyncState.Running -> getString(R.string.qs_sync_running_hint)
            is SyncState.Ok -> getString(R.string.qs_sync_ok_hint, formatTime(state.at))
            is SyncState.Error -> state.reason
            SyncState.Unpaired -> getString(R.string.qs_sync_unpaired_hint)
            SyncState.Idle -> graph.settings.paired?.let { "${it.host}:${it.port}" }
                ?: getString(R.string.qs_sync_idle_hint)
        }
        tile.state = when (state) {
            SyncState.Running -> Tile.STATE_ACTIVE
            SyncState.Unpaired -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = detail
        }
        tile.contentDescription = if (detail.isBlank()) label else "$label · $detail"
        tile.updateTile()
    }

    private fun formatTime(atSeconds: Double): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date((atSeconds * 1000).toLong()))

    /** 未配对时打开 Luma 设置页；API 34+ 用 PendingIntent 版本（Intent 版本已废弃）。 */
    private fun openApp(openSettings: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (openSettings) putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
