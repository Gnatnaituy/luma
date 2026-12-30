import AppKit
import Combine
import CoreImage
import SwiftUI

// MARK: - 设置模型

/// 「局域网同步」设置页的状态与操作。服务默认关闭（协议 §1）；
/// 打开后展示配对二维码，已配对设备可随时撤销。
@MainActor
final class SyncSettingsModel: ObservableObject {
    let engine: SyncEngine
    let server: SyncServer
    let registry: SyncDeviceRegistry
    private let transfer: TransferManager?
    private let defaults: UserDefaults
    private var cancellables: Set<AnyCancellable> = []

    @Published var isServerOn: Bool {
        didSet {
            guard oldValue != isServerOn else { return }
            defaults.set(isServerOn, forKey: SyncServer.enabledStorageKey)
            if isServerOn {
                server.start()
            } else {
                server.stop()
            }
        }
    }
    @Published private(set) var isServerReady = false
    @Published private(set) var pairedDevices: [SyncPairedDevice] = []
    @Published private(set) var qrImage: NSImage?
    @Published private(set) var manualEntryText = ""
    @Published private(set) var pairingExpiresAt: Date?
    @Published private(set) var localAddressMissing = false
    /// 当前在线（最近 24 小时内同步/发现过）的已配对设备 ID。
    @Published private(set) var onlineDeviceIds: Set<String> = []

    init(
        engine: SyncEngine,
        server: SyncServer,
        registry: SyncDeviceRegistry = SyncDeviceRegistry(),
        transfer: TransferManager? = nil,
        defaults: UserDefaults = .standard
    ) {
        self.engine = engine
        self.server = server
        self.registry = registry
        self.transfer = transfer
        self.defaults = defaults
        isServerOn = defaults.object(forKey: SyncServer.enabledStorageKey) as? Bool ?? false
        refreshDevices()

        server.onStateChanged = { [weak self] ready in
            Task { @MainActor in
                guard let self else { return }
                self.isServerReady = ready
                if ready { self.rebuildPairingPresentation() }
            }
        }
        engine.$secretsSyncEnabled
            .sink { [weak self] _ in
                Task { @MainActor in self?.objectWillChange.send() }
            }
            .store(in: &cancellables)
        transfer?.objectWillChange
            .sink { [weak self] _ in
                Task { @MainActor in self?.refreshOnlineStatus() }
            }
            .store(in: &cancellables)
        // 在线状态基于端点 24h TTL：即使没有新事件，过期后也要刷新成离线。
        Timer.publish(every: 60, on: .main, in: .common)
            .autoconnect()
            .sink { [weak self] _ in
                Task { @MainActor in self?.refreshOnlineStatus() }
            }
            .store(in: &cancellables)
    }

    /// 应用启动时恢复上次的选择：开启过就自动监听。
    func restoreServerIfEnabled() {
        if isServerOn {
            server.start()
        }
    }

    func refreshDevices() {
        pairedDevices = registry.devices()
        refreshOnlineStatus()
    }

    /// 从传输端点缓存刷新在线设备集合；nil 传输管理器时全部视为离线。
    func refreshOnlineStatus() {
        let online = Set(transfer?.sendTargets.filter(\.isOnline).map(\.deviceId) ?? [])
        if online != onlineDeviceIds {
            onlineDeviceIds = online
        }
    }

    func isOnline(_ device: SyncPairedDevice) -> Bool {
        onlineDeviceIds.contains(device.deviceId)
    }

    /// 重新生成配对码（旧二维码立即失效）。
    func regeneratePairing() {
        server.renewPairingSession()
        rebuildPairingPresentation()
    }

    /// 二维码会话超过有效期后自动换新：设置页每次出现都会调用，
    /// 避免用户拿到一张 10 分钟前的旧码去扫，配对被静默拒绝。
    func regeneratePairingIfNeeded() {
        guard let session = server.pairingSession, !session.isExpired else {
            regeneratePairing()
            return
        }
        rebuildPairingPresentation()
    }

    func revoke(_ device: SyncPairedDevice) {
        registry.revoke(deviceId: device.deviceId)
        refreshDevices()
    }

    /// 复制到剪贴板的诊断信息：服务状态、地址端口、已配对设备（不含密钥/token）。
    var diagnosticSummary: String {
        var lines: [String] = []
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
        lines.append("Luma v\(version)")
        lines.append("server: \(isServerOn ? "on" : "off"), ready: \(isServerReady)")
        lines.append("port: \(server.port.map(String.init) ?? "-")")
        lines.append("localIPv4: \(SyncLocalAddress.ipv4() ?? "-")")
        lines.append("pairedDevices: \(pairedDevices.count)")
        for device in pairedDevices {
            let status = isOnline(device) ? "online" : "offline"
            lines.append("  - \(device.deviceName) (\(device.deviceId), \(device.platform), \(status))")
        }
        return lines.joined(separator: "\n")
    }

    static func openLocalNetworkSettings() {
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork") else { return }
        NSWorkspace.shared.open(url)
    }

    var secretsSyncEnabled: Bool {
        get { engine.secretsSyncEnabled }
        set { engine.secretsSyncEnabled = newValue }
    }

    /// 组装二维码与手动输入文本。地址拿不到时给出提示而不是空二维码。
    func rebuildPairingPresentation() {
        guard let session = server.pairingSession, let port = server.port else {
            qrImage = nil
            manualEntryText = ""
            pairingExpiresAt = nil
            return
        }
        guard let address = SyncLocalAddress.ipv4() else {
            qrImage = nil
            manualEntryText = ""
            pairingExpiresAt = nil
            localAddressMissing = true
            return
        }
        localAddressMissing = false
        let payload = session.qrPayload(host: address, port: port, macDeviceId: engine.deviceId)
        qrImage = Self.qrImage(for: payload)
        manualEntryText = session.manualEntryText(host: address, port: port, macDeviceId: engine.deviceId)
        // 用会话真实的过期时刻：重建展示（切页/刷新）不会把剩余时间重置成 10 分钟。
        pairingExpiresAt = session.expiresAt
    }

    static func qrImage(for payload: String) -> NSImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(payload.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        // 生成的二维码每个模块只有 1 像素，放大到可显示的尺寸。
        let scale = max(8, 320 / output.extent.width)
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let rep = NSCIImageRep(ciImage: scaled)
        let image = NSImage(size: rep.size)
        image.addRepresentation(rep)
        return image
    }
}

// MARK: - 设置界面

struct SyncSettingsSection: View {
    @ObservedObject var model: SyncSettingsModel

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 14) {
                Image(systemName: "wifi.router")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))
                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("局域网同步", "LAN Sync")).font(.headline)
                    Text(L10n.text(
                        "与 Luma Android 客户端在同一局域网内双向同步日历、天气、股票与两步验证数据，不需要云端账号。",
                        "Two-way sync of calendar, weather, stocks, and two-factor data with the Luma Android client over your local network. No cloud account."
                    ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                }

                Spacer()

                Toggle("", isOn: $model.isServerOn)
                    .toggleStyle(.switch)
                    .labelsHidden()
                    .accessibilityLabel(L10n.text("局域网同步", "LAN Sync"))
            }

            if model.isServerOn {
                if !model.isServerReady {
                    Text(L10n.text("正在启动同步服务…", "Starting the sync service…"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else if model.localAddressMissing {
                    Text(L10n.text(
                        "未找到局域网 IPv4 地址，请确认本机已接入 Wi-Fi 或有线网络后重试。",
                        "No LAN IPv4 address was found. Connect to Wi-Fi or Ethernet and retry."
                    ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                } else {
                    pairingCard
                }
            }

            Divider()

            secretsToggle

            if !model.pairedDevices.isEmpty {
                Divider()
                deviceList
            }

            Divider()
            diagnostics
        }
        .settingsCard()
        .onAppear(perform: model.regeneratePairingIfNeeded)
    }

    private var pairingCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 16) {
                if let qrImage = model.qrImage {
                    Image(nsImage: qrImage)
                        .interpolation(.none)
                        .resizable()
                        .frame(width: 160, height: 160)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 10))
                }

                VStack(alignment: .leading, spacing: 8) {
                    Text(L10n.text("用 Luma Android 端扫码配对", "Pair with the Luma Android app"))
                        .font(.headline)

                    if let expiresAt = model.pairingExpiresAt {
                        Text(L10n.text(
                            "二维码 \(Self.remainingText(expiresAt)) 内有效，手机连上同一 Wi-Fi 后扫描即可。",
                            "The code is valid \(Self.remainingText(expiresAt)). Scan it after joining the same Wi-Fi."
                        ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text(L10n.text("没有相机时可手动输入", "Manual entry when no camera is available"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Text(model.manualEntryText)
                            .font(.system(.caption, design: .monospaced))
                            .textSelection(.enabled)
                            .frame(maxWidth: 320, alignment: .leading)
                    }

                    Button(L10n.text("重新生成配对码", "Regenerate Pairing Code")) {
                        model.regeneratePairing()
                    }
                    .buttonStyle(LumaTextButtonStyle())
                }
            }
        }
        .padding(12)
        .background(LumaTone.controlFill.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))
    }

    private var secretsToggle: some View {
        HStack(spacing: 14) {
            Image(systemName: "lock.badge.clock")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Color.primary)
                .frame(width: 34, height: 34)
                .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

            VStack(alignment: .leading, spacing: 4) {
                Text(L10n.text("同步两步验证密钥", "Sync Two-Factor Secrets")).font(.headline)
                Text(L10n.text(
                    "默认关闭。打开后，两步验证的密钥会加密传输到已配对设备；撤销设备即可随时停用。",
                    "Off by default. When enabled, two-factor secrets are transferred encrypted to paired devices. Revoke a device to stop this at any time."
                ))
                .font(.caption)
                .foregroundStyle(.secondary)
            }

            Spacer()

            Toggle("", isOn: Binding(
                get: { model.secretsSyncEnabled },
                set: { model.secretsSyncEnabled = $0 }
            ))
            .toggleStyle(.switch)
            .labelsHidden()
            .accessibilityLabel(L10n.text("同步两步验证密钥", "Sync Two-Factor Secrets"))
        }
    }

    private var deviceList: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(L10n.text("已配对设备", "Paired Devices")).font(.headline)
            ForEach(model.pairedDevices) { device in
                pairedDeviceRow(device)
            }
        }
    }

    private func pairedDeviceRow(_ device: SyncPairedDevice) -> some View {
        let online = model.isOnline(device)
        return HStack(spacing: 10) {
            Image(systemName: device.platform == "android" ? "iphone" : "desktopcomputer")
                .foregroundStyle(online ? Color.accentColor : Color.secondary)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(device.deviceName)
                    Text(online ? L10n.text("在线", "Online") : L10n.text("离线", "Offline"))
                        .font(.caption2.weight(.medium))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 1)
                        .foregroundStyle(online ? Color.green : Color.secondary)
                        .background(
                            (online ? Color.green : Color.secondary).opacity(0.14),
                            in: Capsule()
                        )
                        .help(online
                            ? L10n.text("最近 24 小时内同步或发现过", "Synced or discovered within 24 hours")
                            : L10n.text("24 小时内未同步，可能离线", "Not seen in 24 h; may be offline"))
                }
                Text(Self.grantedText(device.grantedAt))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Button(L10n.text("撤销", "Revoke")) {
                model.revoke(device)
            }
            .buttonStyle(LumaTextButtonStyle())
        }
        .padding(.vertical, 2)
    }

    private var diagnostics: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(L10n.text("连接诊断", "Connection Diagnostics")).font(.headline)
                Spacer()
                Button(L10n.text("复制诊断信息", "Copy Diagnostics")) {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(model.diagnosticSummary, forType: .string)
                }
                .buttonStyle(LumaTextButtonStyle())
                Button(L10n.text("打开本地网络设置", "Local Network Settings")) {
                    SyncSettingsModel.openLocalNetworkSettings()
                }
                .buttonStyle(LumaTextButtonStyle())
            }
            Text(model.diagnosticSummary)
                .font(.system(.caption, design: .monospaced))
                .foregroundStyle(.secondary)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
            Text(L10n.text(
                "如果手机发现不到 Mac：确认两端连接同一 Wi-Fi（非访客网络/未开启 AP 隔离）、Mac 已开启同步、关闭 VPN，并在「系统设置 → 隐私与安全性 → 本地网络」允许 Luma；部分 Android 机型还需单独允许 Luma 的 WLAN/本地网络权限。",
                "If the phone cannot find the Mac: use the same Wi-Fi (not guest/AP-isolated), enable sync on the Mac, turn off VPN, and allow Luma under System Settings → Privacy & Security → Local Network. Some Android OEMs also require enabling WLAN/local network access for Luma."
            ))
            .font(.caption)
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
        }
    }

    private static func remainingText(_ expiresAt: Date) -> String {
        let seconds = max(0, Int(expiresAt.timeIntervalSinceNow))
        let minutes = (seconds + 59) / 60
        return L10n.text("\(minutes) 分钟", "\(minutes) minutes")
    }

    private static func grantedText(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.dateStyle = .short
        formatter.timeStyle = .short
        return L10n.text("配对于 \(formatter.string(from: date))", "Paired \(formatter.string(from: date))")
    }
}
