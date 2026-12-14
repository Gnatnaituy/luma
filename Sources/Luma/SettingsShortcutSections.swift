import SwiftUI

extension SettingsView {
    var shortcutContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            mainShortcutContent
            keywordShortcutContent
        }
    }

    var mainShortcutContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(L10n.text("主快捷键", "Main Shortcut"))
                .font(.headline)

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("打开空白搜索框", "Open an Empty Search"))
                        .font(.headline)
                    Text(L10n.text(
                        "点击右侧按钮，然后按下新的组合键。",
                        "Click the button on the right, then press a new key combination."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                ShortcutRecorder(shortcut: shortcuts.shortcut, onChange: shortcuts.bind)
                    .frame(width: 190, height: 34)
            }

            Divider()

            Label(
                L10n.text(
                    "快捷键至少需要包含 ⌘、⌥ 或 ⌃，修改后立即生效。",
                    "Shortcuts must include ⌘, ⌥, or ⌃. Changes apply immediately."
                ),
                systemImage: "keyboard"
            )
                .font(.caption)
                .foregroundStyle(.secondary)

            if let errorMessage = shortcuts.errorMessage {
                Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.red)
            }
        }
        .settingsCard()
    }

    var keywordShortcutContent: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(L10n.text("关键词快捷键", "Keyword Shortcuts")).font(.headline)
                Spacer()
                Button {
                    shortcuts.addKeywordBinding()
                } label: {
                    Label(L10n.text("添加", "Add"), systemImage: "plus")
                }
                .buttonStyle(LumaTextButtonStyle())
            }

            if shortcuts.keywordBindings.isEmpty {
                HStack {
                    Spacer()
                    VStack(spacing: 8) {
                        Image(systemName: "keyboard.badge.ellipsis")
                            .font(.system(size: 24))
                            .foregroundStyle(.tertiary)
                        Text(L10n.text("还没有关键词快捷键", "No keyword shortcuts yet"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 24)
                    Spacer()
                }
            } else {
                ForEach(shortcuts.keywordBindings) { binding in
                    keywordRow(binding)
                    if binding.id != shortcuts.keywordBindings.last?.id { Divider() }
                }
            }

            Label(
                L10n.text(
                    "唯一命中时直接进入插件；命中多个结果时展示列表供选择。",
                    "A unique match opens its plugin directly; multiple matches appear in a result list."
                ),
                systemImage: "return"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    @ViewBuilder
    func keywordRow(_ binding: KeywordShortcutBinding) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                TextField(
                    L10n.text("关键词，例如 json、翻译", "Keyword, e.g. json or translate"),
                    text: Binding(
                        get: {
                            shortcuts.keywordBindings.first(where: { $0.id == binding.id })?.keyword ?? ""
                        },
                        set: { shortcuts.updateKeyword(id: binding.id, keyword: $0) }
                    )
                )
                .textFieldStyle(LumaTextFieldStyle())

                ShortcutRecorder(
                    shortcut: binding.shortcut,
                    onChange: { shortcuts.bindKeywordShortcut(id: binding.id, shortcut: $0) }
                )
                .frame(width: 180, height: 34)

                Button(role: .destructive) {
                    shortcuts.removeKeywordBinding(id: binding.id)
                } label: {
                    Image(systemName: "trash")
                        .foregroundStyle(.red.opacity(0.8))
                }
                .buttonStyle(LumaIconButtonStyle())
                .help(L10n.text("删除", "Delete"))
            }

            if shortcuts.keywordErrorIDs.contains(binding.id) {
                Label(
                    L10n.text(
                        "该快捷键已被占用，原绑定保持不变。",
                        "That shortcut is already in use. The previous binding was kept."
                    ),
                    systemImage: "exclamationmark.triangle.fill"
                )
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.red)
            }
        }
    }
}
