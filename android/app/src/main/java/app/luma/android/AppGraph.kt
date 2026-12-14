package app.luma.android

import android.content.Context
import app.luma.android.feature.calendar.CalendarEventStore
import app.luma.android.feature.stocks.StockColorThemeStore
import app.luma.android.feature.stocks.StockDataSourceStore
import app.luma.android.feature.stocks.StockStore
import app.luma.android.feature.transfer.TransferServer
import app.luma.android.feature.transfer.TransferStore
import app.luma.android.feature.twofactor.TwoFactorSecretStore
import app.luma.android.feature.twofactor.TwoFactorStore
import app.luma.android.feature.twofactor.TwoFactorSyncPrefs
import app.luma.android.sync.LanEndpointResolver
import app.luma.android.sync.NsdMacEndpointDiscovery
import app.luma.android.sync.SyncCoordinator
import app.luma.android.sync.SyncSettingsStore
import app.luma.android.sync.SyncableStore

/**
 * 手工依赖装配（契约 §2，整合层接线版）。
 *
 * 四个功能模块的 6 个 SyncableStore 全部注入 SyncCoordinator：
 * 日历事件、股票自选、涨跌颜色、股票数据源、两步验证账户、
 * 两步验证密钥（受本地开关控制）。传输记录只留在本机，不参与同步。
 *
 * 发现式寻址：LanEndpointResolver = NSD 发现 Mac + 候选排序（发现 → 最近成功 → 配对初始地址）；
 * 解除配对（手动或 401）时经 settings.onPairingCleared 停止 TransferServer 并注销 NSD 广告。
 */
class AppGraph(context: Context) {

    val settings = SyncSettingsStore(context)

    /** 局域网发现式寻址解析器（同步 / 配对 / 文件发送共用）。 */
    val lanEndpointResolver = LanEndpointResolver(NsdMacEndpointDiscovery(context))

    // feature/calendar
    val calendarStore = CalendarEventStore(context)

    // feature/stocks
    val stocksStore = StockStore(context)
    val stocksColorThemeStore = StockColorThemeStore(context)
    val stocksDataSourceStore = StockDataSourceStore(context)

    // feature/twofactor：密钥数据集店先建，账户店共享同一密钥表（模块要求）。
    val twofactorSecretStore = TwoFactorSecretStore(context)
    val twofactorStore = TwoFactorStore(context, twofactorSecretStore)
    val twofactorPrefs = TwoFactorSyncPrefs(context)

    /**
     * 密钥同步开关只由模块偏好 `twofactor-sync-prefs.json` 持有：
     * `TwoFactorSecretStore.eligibleForEnvelope/applyRecords` 与设置页都读写这一份值，
     * 协调器不再做第二层过滤。
     */
    val twofactorSettings = TwoFactorSettings(twofactorSecretStore)

    // feature/transfer：接收服务与记录（协议 §1：端口随同步信封带给 Mac）。
    val transferStore = TransferStore(context)
    val transferServer = TransferServer(context, settings, transferStore)

    val syncCoordinator = SyncCoordinator(
        context = context,
        stores = listOf(
            calendarStore,
            stocksStore,
            stocksColorThemeStore,
            stocksDataSourceStore,
            twofactorStore,
            twofactorSecretStore,
        ),
        settings = settings,
        transferPortProvider = { if (transferServer.isRunning) transferServer.port else null },
        endpointResolver = lanEndpointResolver,
    )

    init {
        // 解除配对（手动或 401）后停止接收服务与 NSD 广告，避免向已撤销配对继续暴露端点。
        settings.onPairingCleared = { transferServer.stop() }
        // 已配对就随进程启动接收服务（幂等；未配对时传输页会在配对后启动）。
        if (settings.paired != null) {
            transferServer.start()
        }
    }
}

/** 设置页对两步验证偏好的统一门面：同步密钥开关与隐藏验证码开关。 */
class TwoFactorSettings(
    private val secretStore: TwoFactorSecretStore,
) {
    var syncSecretsEnabled: Boolean
        get() = secretStore.syncSecretsEnabled
        set(value) {
            secretStore.syncSecretsEnabled = value
        }

    var hidesCodes: Boolean
        get() = secretStore.hidesCodes
        set(value) {
            secretStore.hidesCodes = value
        }
}
