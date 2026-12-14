import SwiftUI

extension SettingsView {
    var pluginContent: some View {
        PluginManagementView(plugins: plugins)
    }

    var clipboardContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("图片预览", "Image Preview"))
                        .font(.headline)
                    Text(L10n.text(
                        "大图会直接铺开截图，不用点开也能大致看清内容；紧凑只保留缩略图，列表更密。",
                        "Large spreads screenshots out so they are recognizable without expanding; Compact keeps thumbnails only for a denser list."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.imagePreviewSize },
                        set: { clipboard.updateImagePreviewSize($0) }
                    ),
                    values: ClipboardImagePreviewSize.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("历史保存时长", "History Retention"))
                        .font(.headline)
                    Text(L10n.text(
                        "超过时长的未收藏记录会自动从本机清理。",
                        "Unfavorited items older than this are removed automatically."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.retentionPeriod },
                        set: { clipboard.updateRetentionPeriod($0) }
                    ),
                    values: ClipboardRetentionPeriod.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("图片存储上限", "Image Storage Limit"))
                        .font(.headline)
                    Text(L10n.text(
                        "达到上限后优先清理最旧的未收藏图片；相同图片只保存一份。",
                        "When the limit is reached, the oldest unfavorited images are removed first. Duplicate images are stored once."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.storageLimit },
                        set: { clipboard.updateStorageLimit($0) }
                    ),
                    values: ClipboardStorageLimit.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            Label(
                L10n.text(
                    "收藏记录不受保存时长限制，只会在手动取消收藏或删除后清理。",
                    "Favorites ignore the retention period and are removed only when unfavorited or deleted."
                ),
                systemImage: "star.fill"
            )
                .font(.caption)
                .foregroundStyle(.secondary)

            Label(
                L10n.text(
                    "缩短保存时长会立即清理已经过期的未收藏记录。",
                    "Reducing retention immediately removes expired unfavorited items."
                ),
                systemImage: "clock.arrow.circlepath"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    var twoFactorContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("复制后收起面板", "Hide Panel After Copying"))
                        .font(.headline)
                    Text(L10n.text(
                        "复制验证码后立即隐藏 Luma，方便直接粘贴到目标窗口。",
                        "Hide Luma right after copying a code so it can be pasted immediately."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.autoDismissesAfterCopy },
                        set: { twoFactor.autoDismissesAfterCopy = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("隐藏验证码", "Hide Codes"))
                        .font(.headline)
                    Text(L10n.text(
                        "只显示占位符，适合投屏或旁边有人时使用；复制验证码仍然可用。插件的眼睛按钮与 ⌘H 也能随时切换，状态会保留。",
                        "Show placeholders instead of digits — useful when sharing your screen. Copying still works. The eye button in the plugin and ⌘H toggle the same switch, and the choice is remembered."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.hidesCodes },
                        set: { twoFactor.hidesCodes = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("即将失效时提醒", "Highlight Expiring Codes"))
                        .font(.headline)
                    Text(L10n.text(
                        "剩余时间不足 5 秒时把验证码与倒计时环标红。",
                        "Mark codes and countdown rings red when fewer than 5 seconds remain."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.highlightsExpiringCodes },
                        set: { twoFactor.highlightsExpiringCodes = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("账户", "Accounts"))
                        .font(.headline)
                    Text(L10n.text(
                        "共 \(twoFactor.accounts.count) 个账户，密钥保存在 macOS 钥匙串，导出配置时不会包含。",
                        "\(twoFactor.accounts.count) accounts. Secrets live in the macOS Keychain and are never exported."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if isConfirmingTwoFactorReset {
                    HStack(spacing: 8) {
                        Button(L10n.text("确认清空", "Clear All"), role: .destructive) {
                            twoFactor.removeAll()
                            isConfirmingTwoFactorReset = false
                        }
                        .buttonStyle(LumaTextButtonStyle(emphasis: .destructive))
                        Button(L10n.text("取消", "Cancel")) {
                            isConfirmingTwoFactorReset = false
                        }
                        .buttonStyle(LumaTextButtonStyle())
                    }
                    .fixedSize()
                } else {
                    Button(L10n.text("清空全部账户", "Clear All Accounts"), role: .destructive) {
                        isConfirmingTwoFactorReset = true
                    }
                    .buttonStyle(LumaTextButtonStyle(emphasis: .destructive))
                    .disabled(twoFactor.accounts.isEmpty)
                }
            }

            if twoFactor.secretsUnavailable {
                Label(
                    L10n.text(
                        "当前无法读取钥匙串，两步验证验证码会暂时不可用；在系统弹窗中选择「始终允许」后即可恢复。",
                        "The Keychain is not readable right now, so codes are temporarily unavailable. Choose \"Always Allow\" in the system prompt to restore access."
                    ),
                    systemImage: "lock.trianglebadge.exclamationmark"
                )
                    .font(.caption)
                    .foregroundStyle(.orange)
            } else if twoFactor.missingSecretCount > 0 {
                Label(
                    L10n.text(
                        "\(twoFactor.missingSecretCount) 个账户在钥匙串里找不到密钥，请在插件中重新添加。",
                        "\(twoFactor.missingSecretCount) accounts have no secret in the Keychain. Add them again in the plugin."
                    ),
                    systemImage: "exclamationmark.triangle.fill"
                )
                    .font(.caption)
                    .foregroundStyle(.orange)
            }

            Label(
                L10n.text(
                    "二维码截图只在本机用 Vision 识别，不会上传到任何服务器。",
                    "QR screenshots are decoded on device with Vision and never leave the Mac."
                ),
                systemImage: "lock.shield"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    var stockContent: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(L10n.text("行情数据源", "Market Data Source"))
                .font(.headline)

            HStack(spacing: 8) {
                ForEach(StockDataSource.allCases) { source in
                    LumaSelectionButton(
                        title: source.title,
                        isSelected: stocks.dataSource == source,
                        action: { stocks.setDataSource(source) }
                    )
                }
            }

            Text(stocks.dataSource.subtitle + L10n.text(
                "。切换后请在股票插件中刷新已有记录。",
                ". Refresh existing records in the Stocks plugin after switching."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)

            Divider()

            Text(L10n.text("涨跌颜色", "Price Colors"))
                .font(.headline)

            HStack(spacing: 8) {
                ForEach(StockColorTheme.allCases) { theme in
                    LumaSelectionButton(
                        title: theme.title,
                        isSelected: stocks.colorTheme == theme,
                        action: { stocks.setColorTheme(theme) }
                    )
                }
            }

            Divider()

            HStack(spacing: 10) {
                Text(L10n.text("上涨 +2.35%", "Up +2.35%"))
                    .foregroundStyle(stocks.colorTheme.risingColor)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(stocks.colorTheme.risingColor.opacity(0.1), in: Capsule())
                Text(L10n.text("下跌 -1.28%", "Down -1.28%"))
                    .foregroundStyle(stocks.colorTheme.fallingColor)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(stocks.colorTheme.fallingColor.opacity(0.1), in: Capsule())
            }
            .font(.system(.caption, design: .monospaced).weight(.semibold))

            Text(L10n.text(
                "颜色设置会同时应用到股票列表、涨跌幅和走势图。",
                "The selected colors apply to the stock list, price changes, and charts."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    var weatherContent: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(L10n.text("天气数据源", "Weather Data Source"))
                .font(.headline)

            LumaFlowLayout(horizontalSpacing: 8, verticalSpacing: 8) {
                ForEach(WeatherDataSource.allCases) { source in
                    LumaSelectionButton(
                        title: source.title,
                        isSelected: weather.dataSource == source,
                        action: { weather.setDataSource(source) }
                    )
                }
            }

            Text(weather.dataSource.subtitle + L10n.text(
                "。切换后请在天气插件中刷新已有地点。",
                ". Refresh saved locations in the Weather plugin after switching."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)

            Divider()

            VStack(alignment: .leading, spacing: 8) {
                Label(L10n.text("无需 API Key", "No API Key Required"), systemImage: "checkmark.shield")
                    .font(.subheadline.weight(.semibold))
                Text(L10n.text(
                    "自动模式及四个来源均无需密钥；按地点坐标或最近气象站查询，不会在后台自动轮询。",
                    "Automatic mode and all four sources require no key. Queries use coordinates or the nearest station and never poll in the background."
                ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .settingsCard()
    }

}
