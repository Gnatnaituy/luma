import AppKit
import SwiftUI

/// 截图编辑器与就地编辑覆盖层共用的标注工具栏。
struct ScreenshotAnnotationToolbar: View {
    @ObservedObject var model: ScreenshotEditorModel
    let handle: AnnotationCanvasHandle
    let onCopy: () -> Void
    let onSave: () -> Void
    let onCancel: () -> Void
    var onScroll: (() -> Void)? = nil

    var body: some View {
        HStack(spacing: 5) {
            ForEach(ScreenshotTool.allCases) { tool in
                toolButton(tool)
            }
            separator
            ForEach(Array(ScreenshotColor.palette.enumerated()), id: \.offset) { _, color in
                colorButton(color)
            }
            separator
            ForEach(ScreenshotLineWidth.allCases) { width in
                widthButton(width)
            }
            Spacer(minLength: 6)
            Button {
                handle.commitTextEditing()
                model.undo()
            } label: {
                Image(systemName: "arrow.uturn.backward")
            }
            .buttonStyle(LumaIconButtonStyle(size: 28))
            .disabled(!model.canUndo)
            .help(L10n.text("撤销 (⌘Z)", "Undo (⌘Z)"))

            Button {
                handle.commitTextEditing()
                model.redo()
            } label: {
                Image(systemName: "arrow.uturn.forward")
            }
            .buttonStyle(LumaIconButtonStyle(size: 28))
            .disabled(!model.canRedo)
            .help(L10n.text("重做 (⇧⌘Z)", "Redo (⇧⌘Z)"))

            if let onScroll {
                Button(action: onScroll) {
                    Image(systemName: "arrow.up.and.down.text.horizontal")
                }
                .buttonStyle(LumaIconButtonStyle(size: 28))
                .help(L10n.text("滚动截图", "Scroll Capture"))
            }

            separator

            Button(action: onCancel) {
                Text(L10n.text("取消", "Cancel"))
            }
            .buttonStyle(LumaTextButtonStyle(height: 28))
            .help(L10n.text("关闭并丢弃 (Esc)", "Close and Discard (Esc)"))

            Button(action: onSave) {
                Image(systemName: "square.and.arrow.down")
            }
            .buttonStyle(LumaIconButtonStyle(size: 28))
            .help(L10n.text("保存为 PNG (⌘S)", "Save as PNG (⌘S)"))

            Button(action: onCopy) {
                Label(L10n.text("复制", "Copy"), systemImage: "checkmark")
            }
            .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 28))
            .help(L10n.text("复制到剪贴板并关闭 (⌘C / Enter)", "Copy to clipboard and close (⌘C / Enter)"))
        }
        .padding(.horizontal, 10)
        .frame(height: 46)
        .background(Color(nsColor: .windowBackgroundColor))
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(Color.primary.opacity(0.1))
                .frame(height: 1)
        }
    }

    private var separator: some View {
        Rectangle()
            .fill(Color.primary.opacity(0.12))
            .frame(width: 1, height: 20)
            .padding(.horizontal, 2)
    }

    private func toolButton(_ tool: ScreenshotTool) -> some View {
        let selected = model.selectedTool == tool
        return Button {
            handle.commitTextEditing()
            model.selectTool(tool)
        } label: {
            Image(systemName: tool.symbol)
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(selected ? Color.accentColor : Color.primary)
                .frame(width: 28, height: 28)
                .background(
                    selected ? Color.accentColor.opacity(0.16) : LumaTone.controlFill,
                    in: RoundedRectangle(cornerRadius: 7, style: .continuous)
                )
                .overlay {
                    if selected {
                        LumaRimStroke(cornerRadius: 7)
                    }
                }
        }
        .buttonStyle(.plain)
        .help("\(tool.title) (\(tool.shortcutKey.uppercased()))")
    }

    private func colorButton(_ color: ScreenshotColor) -> some View {
        let selected = model.selectedColor == color
        return Button {
            handle.commitTextEditing()
            model.setColor(color)
        } label: {
            Circle()
                .fill(Color(nsColor: color.nsColor))
                .frame(width: 17, height: 17)
                .overlay {
                    Circle().strokeBorder(Color.primary.opacity(0.18), lineWidth: 1)
                }
                .padding(4)
                .background(
                    selected ? Color.accentColor.opacity(0.16) : Color.clear,
                    in: RoundedRectangle(cornerRadius: 7, style: .continuous)
                )
        }
        .buttonStyle(.plain)
        .help(L10n.text("颜色", "Color"))
    }

    private func widthButton(_ width: ScreenshotLineWidth) -> some View {
        let selected = model.selectedLineWidth == width.rawValue
        let dot = min(12, 4 + width.rawValue)
        return Button {
            handle.commitTextEditing()
            model.setLineWidth(width.rawValue)
        } label: {
            Circle()
                .fill(Color.primary)
                .frame(width: dot, height: dot)
                .frame(width: 28, height: 28)
                .background(
                    selected ? Color.accentColor.opacity(0.16) : LumaTone.controlFill,
                    in: RoundedRectangle(cornerRadius: 7, style: .continuous)
                )
        }
        .buttonStyle(.plain)
        .help(width.title)
    }
}

struct ScreenshotEditorRootView: View {
    @ObservedObject var model: ScreenshotEditorModel
    let displayImageSize: CGSize
    let handle: AnnotationCanvasHandle
    let onCopy: () -> Void
    let onSave: () -> Void
    let onDefaultAction: () -> Void
    let onCancel: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            ScreenshotAnnotationToolbar(
                model: model,
                handle: handle,
                onCopy: onCopy,
                onSave: onSave,
                onCancel: onCancel
            )
            Rectangle()
                .fill(Color.primary.opacity(0.1))
                .frame(height: 1)
            ScrollView([.vertical], showsIndicators: true) {
                HStack(spacing: 0) {
                    Spacer(minLength: 0)
                    AnnotationCanvasViewRepresentable(
                        model: model,
                        handle: handle,
                        onCopy: onCopy,
                        onSave: onSave,
                        onDefaultAction: onDefaultAction,
                        onCancel: onCancel
                    )
                    .frame(width: displayImageSize.width, height: displayImageSize.height)
                    Spacer(minLength: 0)
                }
                .frame(maxWidth: .infinity)
            }
            .background(Color.black.opacity(0.86))
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Color(nsColor: .windowBackgroundColor))
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay {
            LumaRimStroke(cornerRadius: 12)
        }
        .onAppear {
            handle.focusCanvas()
        }
        .onChange(of: model.selectedTool) { _, _ in
            handle.focusCanvas()
        }
    }
}
