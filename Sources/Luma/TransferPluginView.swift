import AppKit
import SwiftUI
import UniformTypeIdentifiers

/// 「文件传输」插件页：LocalSend 式的双向传输（docs/transfer-protocol.md）。
///
/// - 发送：选择/拖入文件或输入文本片段 → 目标手机（来自同步端点缓存）→ 分块加密上传；
/// - 接收：`~/Downloads/Luma`，默认自动接收，完成弹系统通知；
/// - 传输记录：双端各自留存，收/发列表在此汇总。
struct TransferPluginView: View {
    @ObservedObject var transfer: TransferManager
    @State private var selectedTargetID: String?
    @State private var textSnippet = ""
    @State private var isDropTargeted = false
    @State private var sendingText = false

    private let columns = [GridItem(.flexible(minimum: 80)), GridItem(.flexible(minimum: 80))]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                targetSection

                sendSection

                receiveSection

                if !transfer.sendTasks.isEmpty {
                    sendQueueSection
                }

                recordsSection
            }
            .padding(12)
        }
        .onAppear {
            if selectedTargetID == nil {
                selectedTargetID = transfer.sendTargets.first?.deviceId
            }
        }
    }

    // MARK: - 目标设备

    private var targetSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("arrow.right.circle", L10n.text("目标设备", "Target Device"))
            let targets = transfer.sendTargets
            if targets.isEmpty {
                Text(L10n.text(
                    "还没有配对的手机。在「设置 → 局域网同步」里用手机扫码配对后，这里就能看到它。",
                    "No paired phone yet. Pair one in Settings → LAN Sync and it will appear here."
                ))
                .font(.caption)
                .foregroundStyle(.secondary)
            } else {
                ForEach(targets) { target in
                    HStack(spacing: 10) {
                        Image(systemName: "iphone")
                            .foregroundStyle(target.isOnline ? Color.accentColor : Color.secondary)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(target.deviceName)
                            Text(target.isOnline
                                ? L10n.text("在线 · \(target.endpoint?.ip ?? "")", "Online · \(target.endpoint?.ip ?? "")")
                                : L10n.text("24 小时内未同步，可能离线", "Not seen in 24 h; may be offline"))
                                .font(.caption)
                                .foregroundStyle(target.isOnline ? .secondary : Color.orange)
                        }
                        Spacer()
                        if target.deviceId == selectedTargetID {
                            Image(systemName: "checkmark.circle.fill")
                                .foregroundStyle(Color.accentColor)
                        }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { selectedTargetID = target.deviceId }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    // MARK: - 发送

    private var sendSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("paperplane", L10n.text("发送", "Send"))

            HStack(spacing: 10) {
                Button {
                    pickFiles()
                } label: {
                    Label(L10n.text("选择文件…", "Choose Files…"), systemImage: "folder")
                }
                .buttonStyle(LumaTextButtonStyle())
                .disabled(selectedTarget == nil)

                Spacer()
            }

            RoundedRectangle(cornerRadius: 10)
                .fill(isDropTargeted ? Color.accentColor.opacity(0.12) : LumaTone.controlFill)
                .frame(height: 64)
                .overlay {
                    Text(L10n.text("把文件拖到这里发送到手机", "Drop files here to send to the phone"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .onDrop(of: [.fileURL], isTargeted: $isDropTargeted) { providers in
                    handleDrop(providers)
                }

            HStack(spacing: 10) {
                TextField(L10n.text("或发送一段文本片段…", "Or send a text snippet…"), text: $textSnippet)
                    .textFieldStyle(LumaTextFieldStyle())
                    .onSubmit(sendText)
                Button(action: sendText) {
                    if sendingText { ProgressView().controlSize(.small) }
                    else { Image(systemName: "arrow.up.circle") }
                }
                .buttonStyle(LumaIconButtonStyle())
                .disabled(selectedTarget == nil || textSnippet.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .help(L10n.text("发送文本", "Send Text"))
            }
        }
    }

    // MARK: - 发送队列

    private var sendQueueSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("clock.arrow.circlepath", L10n.text("正在发送", "Sending"))
            ForEach(transfer.sendTasks) { task in
                HStack(spacing: 10) {
                    Image(systemName: task.errorMessage == nil ? "doc" : "exclamationmark.triangle")
                        .foregroundStyle(task.errorMessage == nil ? Color.secondary : Color.orange)
                    VStack(alignment: .leading, spacing: 3) {
                        HStack {
                            Text(task.name).lineLimit(1)
                            Spacer()
                            Text(Self.progressText(task))
                                .font(.caption.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                        if task.errorMessage == nil && !task.isFinished {
                            ProgressView(value: task.progress)
                        }
                        if let error = task.errorMessage {
                            Text(error)
                                .font(.caption)
                                .foregroundStyle(.orange)
                                .lineLimit(2)
                        }
                    }
                }
                .padding(.vertical, 3)
            }
        }
    }

    // MARK: - 接收

    private var receiveSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("arrow.down.circle", L10n.text("接收", "Receive"))
            HStack(spacing: 10) {
                Toggle(L10n.text("自动接收文件", "Auto-receive files"), isOn: $transfer.isReceivingEnabled)
                    .toggleStyle(.switch)
                    .controlSize(.small)
                Spacer()
                Button(L10n.text("打开下载文件夹", "Open Downloads Folder")) {
                    openDownloadsFolder()
                }
                .buttonStyle(LumaTextButtonStyle())
            }
            Text(L10n.text(
                "文件保存到 ~/Downloads/Luma；手机发来的文本片段会自动复制到剪贴板。",
                "Files are saved to ~/Downloads/Luma. Text snippets from the phone are copied to the clipboard."
            ))
            .font(.caption)
            .foregroundStyle(.secondary)
        }
    }

    // MARK: - 传输记录

    private var recordsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("clock", L10n.text("传输记录", "Transfer History"))
            if transfer.records.isEmpty {
                Text(L10n.text("还没有传输记录", "No transfers yet"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(transfer.records.prefix(30)) { record in
                    HStack(spacing: 10) {
                        Image(systemName: record.direction == "received" ? "arrow.down.circle" : "arrow.up.circle")
                            .foregroundStyle(record.status == "done" ? Color.accentColor : Color.orange)
                        VStack(alignment: .leading, spacing: 2) {
                            HStack {
                                Text(record.name).lineLimit(1)
                                Spacer()
                                Text(Self.sizeText(record.size))
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                            HStack {
                                Text("\(record.direction == "received" ? L10n.text("来自", "From") : L10n.text("发往", "To")) \(record.peer)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Text(Self.timeText(record.at))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if record.direction == "received", !record.path.isEmpty {
                            Button(L10n.text("显示", "Reveal")) {
                                NSWorkspace.shared.selectFile(record.path, inFileViewerRootedAtPath: "")
                            }
                            .buttonStyle(LumaTextButtonStyle())
                        }
                    }
                    .padding(.vertical, 3)
                    Divider()
                }
            }
        }
    }

    // MARK: - 操作

    private var selectedTarget: TransferManager.SendTarget? {
        transfer.sendTargets.first { $0.deviceId == selectedTargetID }
    }

    private func pickFiles() {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        guard panel.runModal() == .OK, let target = selectedTarget else { return }
        for url in panel.urls {
            Task { await transfer.send(fileURL: url, to: target) }
        }
    }

    private func handleDrop(_ providers: [NSItemProvider]) -> Bool {
        guard let target = selectedTarget else { return false }
        var accepted = false
        for provider in providers {
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                guard let data = item as? Data,
                      let url = URL(dataRepresentation: data, relativeTo: nil) else { return }
                Task { @MainActor in
                    await transfer.send(fileURL: url, to: target)
                }
            }
            accepted = true
        }
        return accepted
    }

    private func sendText() {
        guard let target = selectedTarget,
              !textSnippet.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        let content = textSnippet
        textSnippet = ""
        sendingText = true
        Task {
            await transfer.send(text: content, to: target)
            sendingText = false
        }
    }

    private func openDownloadsFolder() {
        let directory = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Downloads/Luma")
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        NSWorkspace.shared.open(directory)
    }

    // MARK: - 文案

    private func sectionHeader(_ symbol: String, _ title: String) -> some View {
        Label(title, systemImage: symbol)
            .font(.headline)
    }

    private static func sizeText(_ size: Double) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(size), countStyle: .file)
    }

    private static func progressText(_ task: TransferManager.SendTask) -> String {
        if task.isFinished, task.errorMessage == nil {
            return L10n.text("完成", "Done")
        }
        return "\(ByteCountFormatter.string(fromByteCount: Int64(task.confirmedBytes), countStyle: .file)) / \(ByteCountFormatter.string(fromByteCount: Int64(task.size), countStyle: .file))"
    }

    private static func timeText(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.dateStyle = .short
        formatter.timeStyle = .short
        return formatter.string(from: date)
    }
}
