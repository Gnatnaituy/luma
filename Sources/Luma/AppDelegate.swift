import AppKit
import Carbon.HIToolbox
import Combine
import SwiftUI

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    private let clipboard = ClipboardMonitor()
    private let stocks = StockStore()
    private let weather = WeatherStore()
    private let applicationSettings = ApplicationSettings()
    private let shortcutSettings = ShortcutSettings()
    private let pluginSettings = PluginSettings()
    private let screenshotSettings = ScreenshotSettings()
    private let aiSettings = AISettings()
    private let twoFactor = TwoFactorStore()
    private lazy var translationSettings = TranslationSettings(aiSettings: aiSettings)
    private lazy var calendarEvents = CalendarEventStore(scheduler: SystemCalendarReminderScheduler())
    private lazy var syncEngine = SyncEngine(
        calendar: calendarEvents,
        weather: weather,
        stocks: stocks,
        twoFactor: twoFactor
    )
    private lazy var syncServer = SyncServer(engine: syncEngine, transferHandler: transferManager)
    private lazy var transferManager = TransferManager(macDeviceId: syncEngine.deviceId)
    private lazy var syncSettings = SyncSettingsModel(engine: syncEngine, server: syncServer, transfer: transferManager)
    private var calendarNotificationDelegate: CalendarNotificationDelegate?
    private var pendingCalendarEventID: UUID?
    private var hasCompletedLaunch = false
    private let installedApps = InstalledAppIndex()
    private let recentUsage = RecentUsageStore()
    private let fileSearch = FileSearchIndex()
    private lazy var screenshotController = ScreenshotController(
        clipboard: clipboard,
        settings: screenshotSettings,
        hideLauncher: { [weak self] in self?.panel?.orderOut(nil) }
    )
    private lazy var model = LauncherModel(
        clipboard: clipboard,
        pluginSettings: pluginSettings,
        installedApps: installedApps,
        recentUsage: recentUsage,
        fileSearch: fileSearch
    )
    private var panel: LauncherPanel?
    private var statusItem: NSStatusItem?
    private var hotKey: HotKeyManager?
    private var registeredShortcut = GlobalShortcut.default
    private var screenshotHotKey: HotKeyManager?
    private var registeredScreenshotShortcut: GlobalShortcut?
    private var keywordHotKeys: [UUID: HotKeyManager] = [:]
    private var keywordHotKeyIdentifiers: [UUID: UInt32] = [:]
    private var nextKeywordHotKeyIdentifier: UInt32 = 100
    private var windowPlacement = LauncherWindowPlacement()
    private var panelSizing = LauncherPanelSizing()
    private var panelMinimumHeight: CGFloat = 270
    private let launcherSession = LauncherSession()
    private let serviceProvider = LumaServiceProvider()
    private var pendingURLCommand: LumaURLCommand?
    private var isUserResizingPanel = false
    private var isShowingPastePermissionAlert = false
    private var cancellables = Set<AnyCancellable>()

    func applicationDidFinishLaunching(_ notification: Notification) {
        installCalendarNotificationBridge()
        configureApplicationIcon()
        NSApp.setActivationPolicy(.accessory)
        installServices()
        model.recentDisplayMode = applicationSettings.recentSearchDisplayMode
        buildPanel()
        applicationSettings.applyHandler = { [weak self] isVisible in
            self?.setStatusItemVisible(isVisible)
        }
        applicationSettings.languageApplyHandler = { [weak self] _ in
            self?.updateStatusMenuTitles()
            // 通知文案随界面语言生成，切换语言后重建待发提醒。
            self?.calendarEvents.resyncNotifications()
        }
        setStatusItemVisible(applicationSettings.showsStatusBarIcon)
        clipboard.start()
        installedApps.start()
        // 上次开启过局域网同步就自动恢复监听。
        syncSettings.restoreServerIfEnabled()
        // Bonjour 发现 Android 传输服务（`_luma._tcp`），让 Mac→Android 文件发送
        // 不依赖可能已过期的内网地址缓存。
        transferManager.startDiscovery()

        shortcutSettings.applyHandler = { [weak self] shortcut in
            self?.replaceHotKey(with: shortcut) ?? false
        }
        shortcutSettings.keywordApplyHandler = { [weak self] id, previous, shortcut in
            self?.replaceKeywordHotKey(id: id, previous: previous, with: shortcut) ?? false
        }
        if !replaceHotKey(with: shortcutSettings.shortcut) {
            if shortcutSettings.shortcut == .default {
                shortcutSettings.reportRegistrationFailure()
            } else {
                shortcutSettings.bind(.default)
            }
        }
        for binding in shortcutSettings.keywordBindings {
            guard let shortcut = binding.shortcut else { continue }
            if !replaceKeywordHotKey(id: binding.id, previous: nil, with: shortcut) {
                shortcutSettings.reportKeywordRegistrationFailure(id: binding.id)
            }
        }
        screenshotSettings.applyHandler = { [weak self] shortcut in
            self?.replaceScreenshotHotKey(with: shortcut) ?? false
        }
        syncScreenshotHotKeyState()
        pluginSettings.objectWillChange
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                DispatchQueue.main.async {
                    self?.syncScreenshotHotKeyState()
                }
            }
            .store(in: &cancellables)
        observePresentation()

        showPanel()
        hasCompletedLaunch = true
        presentPendingCalendarReminder()
        processPendingURLCommand()
    }

    private func installServices() {
        NSApp.servicesProvider = serviceProvider
        serviceProvider.onTranslate = { [weak self] text in
            DispatchQueue.main.async {
                self?.translateWithLuma(text)
            }
        }
        serviceProvider.onSend = { [weak self] files, text in
            DispatchQueue.main.async {
                self?.sendToPhone(files: files, text: text)
            }
        }
    }

    /// 通知代理需要在启动早期安装，否则「点击通知启动 Luma」的响应拿不到。
    private func installCalendarNotificationBridge() {
        calendarNotificationDelegate = CalendarNotificationBridge.install(
            onOpenEvent: { [weak self] eventID in
                // 系统回调线程不固定，统一回主线程再动 UI 与模型。
                DispatchQueue.main.async {
                    self?.presentCalendarReminder(eventID: eventID)
                }
            },
            onOpenTransfer: { path in
                DispatchQueue.main.async {
                    NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: path)])
                }
            }
        )
    }

    private func presentCalendarReminder(eventID: UUID) {
        pendingCalendarEventID = eventID
        guard hasCompletedLaunch else { return }
        presentPendingCalendarReminder()
    }

    /// 点击提醒后打开日历并定位事件日期。若点击发生在启动完成前，先记下事件，
    /// 等 `applicationDidFinishLaunching` 末尾面板与模型都准备好再执行。
    private func presentPendingCalendarReminder() {
        guard let eventID = pendingCalendarEventID else { return }
        pendingCalendarEventID = nil
        calendarEvents.requestFocus(on: eventID)
        if panel?.isVisible == true {
            // 冷启动路径上面板已经显示，别再 capture 一次前台 App，避免换屏后定位漂移。
            NSApp.activate(ignoringOtherApps: true)
            panel?.makeKeyAndOrderFront(nil)
        } else {
            showPanel()
        }
        model.openPlugin(.calendar)
    }

    private func configureApplicationIcon() {
        guard
            let iconURL = Bundle.main.url(forResource: "Luma", withExtension: "icns"),
            let icon = NSImage(contentsOf: iconURL)
        else { return }
        icon.isTemplate = false
        NSApp.applicationIconImage = icon
    }

    func applicationWillTerminate(_ notification: Notification) {
        clipboard.stop()
        screenshotController.shutdown()
        transferManager.stopDiscovery()
        // 取消 listener 以发送 Bonjour 注销并尽快释放固定端口 47821。
        syncServer.stop()
    }

    /// 用 Luma 打开导出文件即可批量导入两步验证账户（`open -a Luma <文件>`）。
    ///
    /// 导入必须由 Luma 自己完成：钥匙串条目的访问权限绑在写入方的代码身份上，由其它
    /// 进程代写的条目会在 Luma 读取时逐个弹出授权框。
    func application(_ application: NSApplication, open urls: [URL]) {
        var summaries: [String] = []
        var unreadable: [String] = []

        for url in urls {
            if url.scheme?.lowercased() == "luma" {
                handleLumaURL(url)
                continue
            }
            guard let result = TwoFactorImporter.importFromExportFile(url) else {
                unreadable.append(url.lastPathComponent)
                continue
            }
            guard !result.drafts.isEmpty else {
                unreadable.append(url.lastPathComponent)
                continue
            }
            let summary = twoFactor.addAll(result.drafts)
            summaries.append(url.lastPathComponent + L10n.text("：", ": ") + summary.message)
        }

        guard !summaries.isEmpty || !unreadable.isEmpty else { return }
        var lines = summaries
        if !unreadable.isEmpty {
            lines.append(L10n.text(
                "未找到 otpauth:// 链接：\(unreadable.joined(separator: "、"))",
                "No otpauth:// links found in: \(unreadable.joined(separator: ", "))"
            ))
        }
        presentTwoFactorImportResult(lines.joined(separator: "\n"))
    }

    private func handleLumaURL(_ url: URL) {
        guard let command = LumaURLCommand.parse(url) else { return }
        if !hasCompletedLaunch {
            pendingURLCommand = command
            return
        }
        execute(command)
    }

    private func processPendingURLCommand() {
        guard let command = pendingURLCommand else { return }
        pendingURLCommand = nil
        execute(command)
    }

    private func execute(_ command: LumaURLCommand) {
        switch command {
        case .translate(let text):
            translateWithLuma(text)
        case .send(let text):
            sendToPhone(files: [], text: text)
        case .openPlugin(let plugin):
            showPanel()
            model.openPlugin(plugin)
        case .shareInbox(let session):
            handleShareInbox(session)
        }
    }

    private func handleShareInbox(_ session: String) {
        guard let payload = ShareInbox.consume(session: session) else {
            ShareInbox.cleanup(session: session)
            return
        }
        sendToPhone(files: payload.files, text: payload.text) {
            ShareInbox.cleanup(session: session)
        }
    }

    private func translateWithLuma(_ text: String) {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        if !hasCompletedLaunch {
            pendingURLCommand = .translate(text: text)
            return
        }
        showPanel()
        model.openPlugin(.translate, input: text)
    }

    private func sendToPhone(files: [URL], text: String?, cleanup: (() -> Void)? = nil) {
        let trimmedText = text?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasText = !(trimmedText ?? "").isEmpty
        guard !files.isEmpty || hasText else {
            cleanup?()
            return
        }
        let targets = transferManager.sendTargets
        guard let target = targets.first(where: { $0.isOnline }) ?? targets.first else {
            showPanel()
            model.openPlugin(.transfer)
            presentMessage(
                L10n.text("还没有配对的手机", "No Paired Phone Yet"),
                L10n.text(
                    "请先在「设置 → 局域网同步」里与 Android 端配对，然后再发送。",
                    "Pair with the Android app in Settings → LAN Sync first."
                )
            )
            cleanup?()
            return
        }
        Task { @MainActor [weak self] in
            guard let self else {
                cleanup?()
                return
            }
            var sentCount = 0
            for file in files {
                if await self.transferManager.send(fileURL: file, to: target) { sentCount += 1 }
            }
            if hasText, let trimmedText {
                if await self.transferManager.send(text: trimmedText, to: target) { sentCount += 1 }
            }
            cleanup?()
            let total = files.count + (hasText ? 1 : 0)
            if sentCount < total {
                self.presentMessage(
                    L10n.text("发送未完成", "Send Incomplete"),
                    L10n.text(
                        "已发送 \(sentCount)/\(total) 项，请打开文件传输插件查看失败原因。",
                        "Sent \(sentCount)/\(total) items. Open the File Transfer plugin for details."
                    )
                )
            }
        }
    }

    private func presentMessage(_ title: String, _ text: String) {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = text
        alert.alertStyle = .informational
        alert.addButton(withTitle: L10n.text("好", "OK"))
        if let panel, panel.isVisible {
            alert.beginSheetModal(for: panel)
        } else {
            NSApp.activate(ignoringOtherApps: true)
            alert.runModal()
        }
    }

    private func presentTwoFactorImportResult(_ text: String) {
        // 随文件启动时这个回调早于 applicationDidFinishLaunching，面板还没建好；
        // 排到下一个主队列任务，保证提示出现在启动完成之后。
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let alert = NSAlert()
            alert.messageText = L10n.text("两步验证导入结果", "Two-Factor Import Result")
            alert.informativeText = text
            alert.alertStyle = .informational
            alert.addButton(withTitle: L10n.text("好", "OK"))
            if let panel = self.panel, panel.isVisible {
                alert.beginSheetModal(for: panel)
            } else {
                NSApp.activate(ignoringOtherApps: true)
                alert.runModal()
            }
        }
    }

    private func buildPanel() {
        let content = LauncherView(
            model: model,
            clipboard: clipboard,
            stocks: stocks,
            weather: weather,
            applicationSettings: applicationSettings,
            shortcutSettings: shortcutSettings,
            pluginSettings: pluginSettings,
            aiSettings: aiSettings,
            translationSettings: translationSettings,
            twoFactor: twoFactor,
            calendarEvents: calendarEvents,
            sync: syncSettings,
            transfer: transferManager,
            screenshotSettings: screenshotSettings,
            screenshotController: screenshotController,
            pasteClipboardEntry: { [weak self] entry in
                self?.pasteClipboardEntry(entry)
            },
            dismiss: { [weak self] in
                self?.panel?.orderOut(nil)
            }
        )

        let panel = LauncherPanelFactory.make(
            rootView: content,
            height: model.preferredWindowHeight(
                recentDisplayMode: applicationSettings.recentSearchDisplayMode
            )
        )
        panel.delegate = self
        self.panel = panel
    }

    private func buildStatusItem() {
        guard statusItem == nil else { return }
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        item.button?.image = LumaStatusIcon.image
        item.button?.imagePosition = .imageOnly
        item.button?.toolTip = "Luma"

        let menu = NSMenu()
        let show = NSMenuItem(
            title: L10n.text(
                "显示 Luma（\(shortcutSettings.shortcut.displayString)）",
                "Show Luma (\(shortcutSettings.shortcut.displayString))"
            ),
            action: #selector(showFromMenu),
            keyEquivalent: ""
        )
        show.target = self
        menu.addItem(show)

        let screenshotMenu = NSMenu()
        let screenshotRegion = NSMenuItem(
            title: L10n.text(
                "区域截图（\(screenshotSettings.shortcut.displayString)）",
                "Capture Region (\(screenshotSettings.shortcut.displayString))"
            ),
            action: #selector(screenshotRegionFromMenu),
            keyEquivalent: ""
        )
        screenshotRegion.target = self
        screenshotMenu.addItem(screenshotRegion)
        let screenshotWindow = NSMenuItem(
            title: L10n.text("窗口截图", "Capture Window"),
            action: #selector(screenshotWindowFromMenu),
            keyEquivalent: ""
        )
        screenshotWindow.target = self
        screenshotMenu.addItem(screenshotWindow)
        let screenshotFull = NSMenuItem(
            title: L10n.text("截取当前屏幕", "Capture Current Screen"),
            action: #selector(screenshotFullScreenFromMenu),
            keyEquivalent: ""
        )
        screenshotFull.target = self
        screenshotMenu.addItem(screenshotFull)
        let screenshotScroll = NSMenuItem(
            title: L10n.text("滚动截图", "Scroll Capture"),
            action: #selector(screenshotScrollFromMenu),
            keyEquivalent: ""
        )
        screenshotScroll.target = self
        screenshotMenu.addItem(screenshotScroll)
        let screenshotRoot = NSMenuItem(
            title: L10n.text("截图", "Screenshot"),
            action: nil,
            keyEquivalent: ""
        )
        screenshotRoot.submenu = screenshotMenu
        screenshotRoot.isHidden = !pluginSettings.isEnabled(.screenshot)
        menu.addItem(screenshotRoot)
        menu.addItem(.separator())
        let quit = NSMenuItem(
            title: L10n.text("退出 Luma", "Quit Luma"),
            action: #selector(quitApp),
            keyEquivalent: "q"
        )
        quit.target = self
        menu.addItem(quit)
        item.menu = menu
        statusItem = item
    }

    private func setStatusItemVisible(_ isVisible: Bool) {
        if isVisible {
            buildStatusItem()
        } else if let statusItem {
            NSStatusBar.system.removeStatusItem(statusItem)
            self.statusItem = nil
        }
    }

    @objc private func showFromMenu() {
        showPanel()
    }

    @objc private func screenshotRegionFromMenu() {
        screenshotController.startRegionCapture()
    }

    @objc private func screenshotWindowFromMenu() {
        screenshotController.startWindowCapture()
    }

    @objc private func screenshotFullScreenFromMenu() {
        screenshotController.startFullScreenCapture()
    }

    @objc private func screenshotScrollFromMenu() {
        screenshotController.startScrollCaptureFlow()
    }

    @objc private func quitApp() {
        NSApp.terminate(nil)
    }

    private func togglePanel() {
        if panel?.isVisible == true, panel?.isKeyWindow == true {
            panel?.orderOut(nil)
        } else {
            showPanel()
        }
    }

    private func showPanel(initialQuery: String = "") {
        guard let panel else { return }
        installedApps.refresh(maxAge: 30)
        launcherSession.captureBeforePresentation(panel: panel)
        model.prepareForPresentation(query: initialQuery)
        resizePanel(animated: false)
        NSApp.activate(ignoringOtherApps: true)
        panel.makeKeyAndOrderFront(nil)
    }

    private func pasteClipboardEntry(_ entry: ClipboardEntry) {
        launcherSession.paste(
            entry: entry,
            clipboard: clipboard,
            panel: panel
        ) { [weak self] in
            self?.showPastePermissionAlert()
        }
    }

    private func showPastePermissionAlert() {
        guard let panel, !isShowingPastePermissionAlert else { return }
        isShowingPastePermissionAlert = true
        let alert = NSAlert()
        alert.messageText = L10n.text(
            "需要允许 Luma 发送粘贴快捷键",
            "Allow Luma to send the paste shortcut"
        )
        alert.informativeText = L10n.text(
            "条目已复制到剪贴板。请在“系统设置 → 隐私与安全性 → 辅助功能”中启用 Luma，然后再次双击条目。",
            "The item was copied to the clipboard. Enable Luma in System Settings → Privacy & Security → Accessibility, then double-click the item again."
        )
        alert.alertStyle = .informational
        alert.addButton(withTitle: L10n.text("打开系统设置", "Open System Settings"))
        alert.addButton(withTitle: L10n.text("稍后", "Later"))
        alert.beginSheetModal(for: panel) { [weak self] response in
            self?.isShowingPastePermissionAlert = false
            guard response == .alertFirstButtonReturn,
                  let settingsURL = URL(
                      string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility"
                  ) else { return }
            NSWorkspace.shared.open(settingsURL)
        }
    }

    private func observePresentation() {
        // 界面切换与首页数据（最近使用、已安装 App）都会改变目标高度；尺寸请求本身
        // 按目标 frame 去重，因此多路来源不会造成重复动画。
        Publishers.CombineLatest3(model.$query, model.$selectedPlugin, model.$isShowingSettings)
            .map { _ in () }
            .merge(with: model.objectWillChange.map { _ in () })
            .dropFirst()
            .receive(on: RunLoop.main)
            .sink { [weak self] in
                guard let self else { return }
                self.resizePanel(animated: self.panel?.isVisible == true)
            }
            .store(in: &cancellables)

        applicationSettings.$recentSearchDisplayMode
            .dropFirst()
            .receive(on: RunLoop.main)
            .sink { [weak self] mode in
                guard let self else { return }
                self.model.recentDisplayMode = mode
                self.resizePanel(animated: self.panel?.isVisible == true)
            }
            .store(in: &cancellables)
    }

    private func resizePanel(animated: Bool) {
        guard let panel,
              let screen = launcherSession.presentationScreen ?? panel.screen ?? NSScreen.main ?? NSScreen.screens.first
        else { return }
        let width = LumaChromeMetrics.panelWidth
        let target = windowPlacement.target(
            for: model,
            visibleFrame: screen.visibleFrame,
            decorationHeight: LauncherPanelDecoration.height(of: panel)
        )
        panelMinimumHeight = target.minimumHeight
        panel.minSize = NSSize(width: width, height: target.minimumHeight)
        panel.maxSize = NSSize(width: width, height: screen.visibleFrame.height)
        guard panelSizing.shouldApply(target.frame) else { return }
        applyPanelFrame(panel, frame: target.frame, animated: animated)
    }

    /// 应用面板尺寸。
    ///
    /// 不能用 `NSWindow.setFrame(_:display:animate:)` 的动画分支：它是同步的，会一直
    /// 阻塞主线程直到动画播完。在 Liquid Glass 面板上单次实测约 218 ms，而每次切换页面、
    /// 首次输入或清空搜索都会触发一次，用户感知就是「操作有点卡」。走 `animator()` 代理
    /// 交给 Core Animation 后，同样有 0.2 s 的平滑高度过渡（实测有 11 个中间帧），
    /// 但主线程不再被占用，动画期间输入照常响应。
    private func applyPanelFrame(_ panel: LauncherPanel, frame: NSRect, animated: Bool) {
        guard animated else {
            panel.setFrame(frame, display: true, animate: false)
            return
        }
        NSAnimationContext.beginGrouping()
        NSAnimationContext.current.duration = 0.2
        panel.animator().setFrame(frame, display: true)
        NSAnimationContext.endGrouping()
    }

    /// 用户拖动缩放时兜住面板尺寸：宽度固定，高度不低于当前页面所需。
    func windowWillResize(_ sender: NSWindow, to frameSize: NSSize) -> NSSize {
        guard sender === panel else { return frameSize }
        let maximumHeight = (
            FocusedDisplayResolver.screen(containing: sender.frame)
                ?? sender.screen
                ?? NSScreen.main
        )?.visibleFrame.height ?? frameSize.height
        return NSSize(
            width: LumaChromeMetrics.panelWidth,
            height: min(max(frameSize.height, panelMinimumHeight), maximumHeight)
        )
    }

    private func replaceHotKey(with shortcut: GlobalShortcut) -> Bool {
        if pluginSettings.isEnabled(.screenshot),
           registeredScreenshotShortcut == shortcut {
            return false
        }
        let previousShortcut = registeredShortcut
        hotKey = nil

        if let manager = makeHotKey(for: shortcut) {
            hotKey = manager
            registeredShortcut = shortcut
            updateStatusMenuTitles()
            return true
        }

        hotKey = makeHotKey(for: previousShortcut)
        return false
    }

    private func makeHotKey(for shortcut: GlobalShortcut) -> HotKeyManager? {
        HotKeyManager(keyCode: shortcut.keyCode, modifiers: shortcut.modifiers, identifier: 1) { [weak self] in
            self?.togglePanel()
        }
    }

    private func syncScreenshotHotKeyState() {
        let enabled = pluginSettings.isEnabled(.screenshot)
        statusItem?.menu?.item(at: 1)?.isHidden = !enabled
        if !enabled {
            screenshotHotKey = nil
            registeredScreenshotShortcut = nil
            screenshotController.shutdown()
            return
        }
        updateStatusMenuTitles()
        if screenshotHotKey == nil {
            if !replaceScreenshotHotKey(with: screenshotSettings.shortcut) {
                screenshotSettings.reportRegistrationFailure()
            }
        }
    }

    private func replaceScreenshotHotKey(with shortcut: GlobalShortcut) -> Bool {
        guard pluginSettings.isEnabled(.screenshot) else { return true }
        if shortcut == shortcutSettings.shortcut
            || shortcutSettings.keywordBindings.contains(where: { $0.shortcut == shortcut }) {
            return false
        }
        let previous = registeredScreenshotShortcut
        screenshotHotKey = nil
        if let manager = makeScreenshotHotKey(for: shortcut) {
            screenshotHotKey = manager
            registeredScreenshotShortcut = shortcut
            updateStatusMenuTitles()
            return true
        }
        if let previous {
            screenshotHotKey = makeScreenshotHotKey(for: previous)
            registeredScreenshotShortcut = previous
        }
        return false
    }

    private func makeScreenshotHotKey(for shortcut: GlobalShortcut) -> HotKeyManager? {
        HotKeyManager(
            keyCode: shortcut.keyCode,
            modifiers: shortcut.modifiers,
            identifier: 2
        ) { [weak self] in
            self?.screenshotController.startRegionCapture()
        }
    }

    private func replaceKeywordHotKey(
        id: UUID,
        previous: GlobalShortcut?,
        with shortcut: GlobalShortcut?
    ) -> Bool {
        keywordHotKeys[id] = nil
        guard let shortcut else {
            keywordHotKeyIdentifiers[id] = nil
            return true
        }
        if pluginSettings.isEnabled(.screenshot),
           registeredScreenshotShortcut == shortcut {
            if let previous,
               let restored = makeKeywordHotKey(id: id, shortcut: previous, identifier: keywordHotKeyIdentifier(for: id)) {
                keywordHotKeys[id] = restored
            }
            return false
        }

        let identifier = keywordHotKeyIdentifier(for: id)
        if let manager = makeKeywordHotKey(id: id, shortcut: shortcut, identifier: identifier) {
            keywordHotKeys[id] = manager
            return true
        }

        if let previous,
           let restored = makeKeywordHotKey(id: id, shortcut: previous, identifier: identifier) {
            keywordHotKeys[id] = restored
        }
        return false
    }

    private func makeKeywordHotKey(
        id: UUID,
        shortcut: GlobalShortcut,
        identifier: UInt32
    ) -> HotKeyManager? {
        HotKeyManager(
            keyCode: shortcut.keyCode,
            modifiers: shortcut.modifiers,
            identifier: identifier
        ) { [weak self] in
            guard let self else { return }
            self.showPanel(initialQuery: self.shortcutSettings.keyword(for: id) ?? "")
        }
    }

    private func keywordHotKeyIdentifier(for id: UUID) -> UInt32 {
        if let existing = keywordHotKeyIdentifiers[id] { return existing }
        let identifier = nextKeywordHotKeyIdentifier
        nextKeywordHotKeyIdentifier += 1
        keywordHotKeyIdentifiers[id] = identifier
        return identifier
    }

    private func updateStatusMenuTitles() {
        statusItem?.menu?.item(at: 0)?.title = L10n.text(
            "显示 Luma（\(registeredShortcut.displayString)）",
            "Show Luma (\(registeredShortcut.displayString))"
        )
        if let screenshotMenu = statusItem?.menu?.item(at: 1)?.submenu {
            screenshotMenu.item(at: 0)?.title = L10n.text(
                "区域截图（\(screenshotSettings.shortcut.displayString)）",
                "Capture Region (\(screenshotSettings.shortcut.displayString))"
            )
        }
        statusItem?.menu?.item(at: 1)?.isHidden = !pluginSettings.isEnabled(.screenshot)
        statusItem?.menu?.item(at: 3)?.title = L10n.text("退出 Luma", "Quit Luma")
    }

    func windowDidResignKey(_ notification: Notification) {
        guard let panel,
              LauncherPanelDismissalPolicy.shouldDismissOnResignKey(
                  isPresentingSheet: isShowingPastePermissionAlert,
                  hasAttachedSheet: panel.attachedSheet != nil,
                  // 文件选择、导出面板等模态窗口会抢走 key，此时不应收起启动器。
                  hasModalWindow: NSApp.modalWindow != nil,
                  // 系统通知授权弹窗同样会抢走 key，保存事件时面板应保持显示。
                  isRequestingNotificationAuthorization: calendarEvents.isRequestingNotificationAuthorization,
                  // 固定/脱离模式：跨应用操作（拖拽文件等）时不自动收起。
                  isPinned: model.isPinned
              ) else { return }
        panel.orderOut(nil)
    }

    func windowDidMove(_ notification: Notification) {
        guard let window = notification.object as? NSWindow, window === panel else { return }
        guard let screen = FocusedDisplayResolver.screen(containing: window.frame) else { return }
        launcherSession.updateScreen(for: window)
        windowPlacement.remember(frame: window.frame, visibleFrame: screen.visibleFrame)
    }

    func windowWillStartLiveResize(_ notification: Notification) {
        guard let window = notification.object as? NSWindow, window === panel else { return }
        isUserResizingPanel = NSEvent.pressedMouseButtons & 1 == 1
    }

    func windowDidResize(_ notification: Notification) {
        guard isUserResizingPanel,
              let window = notification.object as? NSWindow,
              window === panel else { return }
        windowPlacement.rememberHeight(window.frame.height, for: model.windowHeightContext)
    }

    func windowDidEndLiveResize(_ notification: Notification) {
        guard isUserResizingPanel,
              let window = notification.object as? NSWindow,
              window === panel else { return }
        windowPlacement.rememberHeight(window.frame.height, for: model.windowHeightContext)
        isUserResizingPanel = false
    }
}

final class LauncherPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

/// 创建启动器面板。面板尺寸完全由 `LauncherModel` 计算，所以这里关闭 SwiftUI
/// 内容的尺寸传播：否则内容理想高度会被写成窗口最小高度，把模型高度顶高，
/// 并在动画中反复弹跳（详见 `windowWillResize` 与 `LauncherPanelSizing`）。
enum LauncherPanelFactory {
    static func make<Content: View>(rootView: Content, height: CGFloat) -> LauncherPanel {
        let panel = LauncherPanel(
            contentRect: NSRect(
                x: 0,
                y: 0,
                width: LumaChromeMetrics.panelWidth,
                height: height
            ),
            styleMask: [.titled, .fullSizeContentView, .resizable],
            backing: .buffered,
            defer: false
        )
        panel.title = "Luma"
        panel.titleVisibility = .hidden
        panel.titlebarAppearsTransparent = true
        panel.isMovableByWindowBackground = true
        panel.isReleasedWhenClosed = false
        panel.level = .floating
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .transient]
        panel.backgroundColor = .clear
        panel.isOpaque = false
        panel.hasShadow = true
        LauncherPanelAppearance.hideWindowControls(in: panel)
        panel.minSize = NSSize(width: LumaChromeMetrics.panelWidth, height: 270)
        panel.maxSize = NSSize(width: LumaChromeMetrics.panelWidth, height: 1_200)
        let hostingView = NSHostingView(rootView: rootView)
        hostingView.sizingOptions = []
        panel.contentView = hostingView
        // 立即布局：让标题栏装饰高度可测，窗口起始高度就与 AppKit 的最小高度一致。
        panel.layoutIfNeeded()
        return panel
    }
}
