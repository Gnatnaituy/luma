# Luma 截图功能设计方案

> 状态：已确认并实现（v1）
> 适用版本：macOS 主端（Luma.app，macOS 14.4+，Swift 6 / SwiftUI + AppKit）
> 范围：区域/窗口/全屏截图、标注、滚动截图。不含 OCR、翻译等高级能力；Android 与 Windows 客户端不在本期范围。

## 1. 结论摘要

| 决策项 | 本期选择 |
| --- | --- |
| 截屏技术 | ScreenCaptureKit（`SCScreenshotManager` 静态截图；滚动模式定时抓取），不使用已废弃的 `CGWindowListCreateImage` |
| 交互形态 | 全局快捷键唤起覆盖层 → 框选/选窗 → 进入独立标注编辑窗 → 复制/保存/关闭 |
| 标注能力 | 矩形、椭圆、箭头、画笔、文字、马赛克；选择/移动/删除对象、撤销/重做、颜色与线宽 |
| 滚动截图 | **手动滚动 + 自动拼接**（用户滚动目标应用，Luma 定时抓帧并拼接），不做自动模拟滚动 |
| 输出 | 复制到系统剪贴板并进入 Luma 剪贴板历史（PNG）；另存为 PNG |
| 权限 | 仅需「屏幕录制」授权；滚动截图因为采用手动滚动，不需要辅助功能权限 |
| 集成方式 | 内置插件（可在搜索中唤起） + 菜单栏菜单 + 独立设置分区 + 全局快捷键 |
| 新增依赖 | 无第三方库；仅新增系统框架 `ScreenCaptureKit` |
| 预估工作量 | 约 17–26 人日（不含滚动截图约 11–16 人日） |

## 2. 目标与非目标

### 2.1 目标

- 任意界面按快捷键即可截图，支持框选区域、选择窗口、当前屏幕三种方式。
- 多显示器、Retina/非 Retina 混合缩放、Spaces/全屏应用下坐标与像素正确。
- 截图后可立即标注，复制（PNG）到剪贴板时自动进入 Luma 剪贴板历史。
- 滚动截图可拼接长网页/聊天记录/列表（支持手动上下滚动与反复回看），并进入同一个编辑器做标注与导出。
- 中英文界面完整；快捷键、保存目录等可配置；权限引导清晰。
- 纯原生实现，保持 Luma「无 Electron/WebView、无第三方包」的约束。

### 2.2 非目标（本期不做）

- OCR、翻译、二维码/条码识别、AI 处理。
- 录屏、GIF、视频导出。
- 贴图置顶（Pin）、截图历史画廊、云同步。
- 截图裁剪/旋转/透视、模糊（只做马赛克）、高亮笔、序号标注、更多形状。
- 自动模拟滚动截图；横向滚动截图。
- 跨显示器框选（一次截图只能落在一个显示器内）。
- Android、Windows 端。

## 3. 用户体验

### 3.1 触发入口

1. **全局快捷键**：默认建议 `⌃⇧A`（可改；需与 Luma 现有主快捷键、关键词快捷键互斥，注册失败时在设置里报错并保留旧值）。按下后进入框选模式。
2. **搜索插件**：Luma 启动器搜索「截图 / screenshot / 截屏」，回车进入截图插件页。
3. **菜单栏**：状态栏菜单增加「截图」子菜单：区域截图、窗口截图、当前屏幕、滚动截图。

截图插件页内容（轻量，不承担主流程）：

- 四个动作按钮：区域截图、窗口截图、截取当前屏幕、滚动截图；
- 当前快捷键展示与「修改」入口（跳转设置）；
- 屏幕录制权限状态：已授权 / 未授权（未授权时提供「打开系统设置」）；
- 简短提示：截图会保存到剪贴板历史。

插件可以在「插件管理」中停用；停用后注销截图快捷键、隐藏菜单栏截图入口、搜索结果不再出现，但不会删除已有剪贴板历史。

### 3.2 权限引导

首次进入截图前检查 `CGPreflightScreenCaptureAccess()`：

1. 已授权：直接进入选择覆盖层。
2. 未授权：调用 `CGRequestScreenCaptureAccess()` 触发系统授权弹窗；若仍为未授权（用户拒绝或系统列表未勾选），展示说明弹窗：
   - 文案说明 Luma 需要「屏幕录制」权限才能截图，截图只在本机处理、不上传；
   - 按钮「打开系统设置」打开 `x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture`；
   - 按钮「稍后」。
3. 用户从系统设置返回后，下次触发截图或应用激活时重新检查；如果系统要求重启应用，提示「已授权，请重新打开 Luma 后再试」。
4. 设置页的「截图设置」始终显示权限状态与打开系统设置按钮，方便用户随时检查。

说明：主程序未启用 App Sandbox，不需要新增 entitlement；`Info.plist` 无屏幕录制用途描述键。TCC 授权依赖 `scripts/build-app.sh` 中现有的 ad-hoc designated requirement（`identifier "app.luma.launcher"`）；发布流程切换为 Developer ID 签名后，用户可能需要重新授权一次。

### 3.3 框选区域

- 所有显示器各放一个无边框覆盖窗（`NSWindow`，层级高于普通窗口，可跨 Spaces/全屏应用显示），整体暗化；鼠标所在屏正常可见。
- 鼠标按下并拖动形成选区；选区不能跨出按下时所在的显示器（拖到边缘即钳制，v1 不支持跨屏选区）。
- 选区绘制：暗色遮罩 + 镂空透明区 + 高亮边框 + 8 个缩放手柄；选区外显示当前像素尺寸（如 `1280 × 720 px`）。
- 拖动时实时更新尺寸；松开后保留选区并可继续调整：拖动手柄缩放、拖动选区内部移动（未使用标注工具时）、方向键微调 1px / `Shift` + 方向键 10px。
- 松开鼠标后保留红色选区边框与可调整手柄，并在选区旁显示悬浮工具栏「矩形 / 画笔 / 编辑 / 复制 / 滚动截图 / 取消」；点击「编辑」（或按 `Enter`/双击）才进入独立编辑窗口，原来的选区覆盖层随即关闭，不保留额外红框。`Esc` 取消。
- 覆盖窗设置 `sharingType = .none`，同时 ScreenCaptureKit 的 `SCContentFilter` 排除 Luma 自身窗口，确保覆盖层不会被截进图里。
- 捕获方式：对选区所在显示器截取一整屏静态图（`SCScreenshotManager`），再按选区像素矩形裁剪。选区坐标用 Quartz 全局坐标（左上原点）表示，裁剪前通过 `ScreenshotGeometry` 转成显示器内像素坐标，正确处理负原点与 Retina 缩放。

### 3.4 窗口与全屏截图

- **窗口模式**：覆盖层暗化所有屏幕，鼠标悬停时按 `SCShareableContent.windows`（或窗口列表）命中窗口并高亮其边框，显示应用名/窗口标题；点击捕获该窗口。窗口已关闭或无法捕获时提示并回到选择状态。
- 窗口截图使用 `SCContentFilter(desktopIndependentWindow:)` 捕获窗口本身（不包含被其他窗口遮挡的内容），不抓取鼠标指针。
- **全屏模式**：直接抓取鼠标所在显示器（或插件页/菜单对应的当前显示器）并进入编辑器。多显示器不默认拼接；v1 不提供「所有显示器合成一张」，避免分辨率和缩放混乱。

### 3.5 标注编辑器

常规截图和滚动截图长图都使用独立编辑窗口；普通截图先完成红框选区并显示悬浮工具栏，点击「编辑」后才打开编辑窗口，选区覆盖层随即关闭。核心交互：

- 窗口为自定义无标题栏浮动面板，居中/靠近截图所在屏幕显示，可拖动；`NSApp.activate(ignoringOtherApps: true)` 取得键盘焦点。
- 图片默认按「适应窗口」比例显示（不超过 100%），长截图可纵向滚动；v1 不做缩放/平移工具。窗口关闭后原始截图不保留临时文件。
- 工具栏位于窗口底部（或顶部）：选择/移动、矩形、椭圆、箭头、画笔、文字、马赛克；颜色（默认红，提供预设色板）；线宽（细/中/粗）；撤销/重做；取消/关闭；复制（主按钮）；保存。
- 工具快捷键：`V` 选择、`R` 矩形、`O` 椭圆、`A` 箭头、`P` 画笔、`T` 文字、`M` 马赛克；`⌘Z` 撤销、`⇧⌘Z` 重做、`Delete/Backspace` 删除选中标注、`Enter`（非文字编辑态）= 复制并关闭、`⌘C` 复制、`⌘S` 另存为、`Esc` 关闭并丢弃。
- 文字工具：点击画布插入文本框，覆盖原生 `NSTextView` 进行输入（完整支持中文输入法候选与 marked text），`Esc` 或点击其他位置提交，空文本丢弃；提交后可用选择工具移动/删除。字体为系统字体，大小按屏幕点值换算（见 5.3）。
- 马赛克：拖出矩形后对该区域做像素化处理；导出时与预览使用同一渲染管线，块大小随逻辑点缩放。
- 选择工具：点击已绘制标注可选中并拖动；`Delete` 删除；支持撤销/重做（v1 用轻量命令栈，不持久化）。
- 导出：复制或保存时把底图与标注按原始像素尺寸合成 PNG（`CGImageDestination` / `NSBitmapImageRep`），保留原始分辨率与颜色空间（优先保留 `CGImage.colorSpace`，若目标编码不支持则回退 sRGB），不使用屏幕预览分辨率。
- 复制动作：将 PNG 写入 `NSPasteboard.general`（`.png` 类型），同时通过 `ClipboardMonitor` 的新接口直接写入历史记录（写入剪贴板并调用内部 ingest/promote，避免轮询把系统重新编码的图片再收一遍导致重复条目）。复制成功后关闭编辑窗。
- 保存动作：`NSSavePanel`，默认文件名 `Luma-YYYYMMDD-HHmmss.png`，默认目录取设置项（桌面 / 下载 / 上次目录），保存后关闭编辑窗；写入失败弹窗保留窗口。
- 完成后默认行为可由设置决定：`复制到剪贴板`（默认）/ `仅保存`；v1 不做自动另存副本到固定文件夹的隐式行为，避免用户不知情地落盘。

### 3.6 滚动截图

本期采用 **手动滚动 + 自动拼接**，避免模拟滚动事件带来的辅助功能权限依赖和大量 App 兼容问题。

流程：

1. 在框选模式下先选好区域，点击悬浮工具栏的「滚动截图」（或从插件页/菜单进入）。
2. 覆盖层切换为薄边框 + 非激活悬浮控制条（完成 / 取消 / 重新开始）。边框忽略鼠标事件，控制条使用 `NSPanel`（`.nonactivatingPanel`）保证点击按钮不抢走目标应用焦点；目标应用始终保持前台并接收用户滚动。
3. 提示文案：「在框选区域内上下滚动，Luma 会自动拼接；完成后点击「完成」」。
4. 启动抓帧循环（约 4–5 fps，单次抓帧未结束时跳过本次 tick，使用 `SCScreenshotManager` 对固定区域截图；若性能测试表明开销过大再换 `SCStream`）。
5. 每帧交给 `ScrollStitcher`：检测到新内容则追加到长图并更新进度（当前高度/已抓帧数/「已暂停」状态）；画面无明显变化时不处理。
6. 用户点击「完成」后把长图送入标注编辑器（图片可纵向滚动，可继续标注/复制/保存）；取消则释放所有帧。

拼接策略（`ScrollStitcher`，纯 Swift、可单测）：

- 支持**向下滚动**（内容向上移动、新内容从底部出现）和**向上滚动**（内容向下移动、新内容从顶部出现）；反复滚回已捕获区域只移动视口、不重复追加；横向滚动停止拼接并提示。
- 输入为同尺寸像素帧（RGBA8/CGImage）。用「帧间有符号位移搜索 + 重叠区校验」：先降采样做粗搜索，再在原分辨率细化；只接受重叠区匹配度超过阈值的候选，按位移正负决定顶部补行或底部追加。
- 多水平条带投票，忽略边缘和滚动条列，减少局部动画/固定元素干扰；匹配度不足时不追加，暂停并提示「画面变化较大，建议滚回少许或点击完成」，不静默拼错。
- 固定表头/表尾处理（启发式）：检测跨多帧保持不变的顶部/底部条带，标记为 sticky 区域；后续帧跳过固定表头，底部固定条带只保留最终位置的一份。已知不完美，允许用户取消重来。
- 拼接上限：高度上限（建议 16,384 px，或按解码内存约 256 MB 先到先停），达到上限自动停止并保留当前结果，提示用户分段截图。
- 内存管理：正文按行分块保存，避免向上补行时复制整张长图；只保留当前拼接位图和最近若干帧，不保存全部原始帧；拼接在后台串行执行，主线程只更新进度 UI。
- 兼容性预期：静态网页、聊天记录、Finder/列表类窗口通常可用；虚拟列表/懒加载/视频/滚动动画/无限加载可能出现重复或错位，需要在文档「已知限制」中说明。测试样例覆盖 Safari、Chrome、Finder、备忘录、预览（PDF 连续滚动）、Electron 应用等。

## 4. 技术选型与依据

| 方案 | 结论 | 原因 |
| --- | --- | --- |
| ScreenCaptureKit | 采用 | macOS 14.4 已有 `SCScreenshotManager` 静态截图和 `SCContentFilter` 排除自身窗口，支持多显示器 Retina 原生分辨率；是 Apple 当前推荐路径 |
| `CGWindowListCreateImage` / `CGDisplayCreateImage` | 不采用 | 已废弃，macOS 15+ 行为受限制，不面向未来 |
| `screencapture` 命令行 | 不采用 | 需要子进程、参数拼装和临时文件，权限归属与错误处理不清晰 |
| 第三方截图/标注库 | 不采用 | 违背 Luma 零第三方依赖约定，且滚动拼接与集成仍需自写 |
| SwiftUI Canvas 画布 | 不作为绘制核心 | 预览与导出若走两套绘制容易偏差；用 AppKit `NSView` + 共享 CoreGraphics 渲染器，工具栏仍用 SwiftUI |
| 自动模拟滚动（CGEvent） | 后续可选 | 需要辅助功能权限，且很多 App 不响应合成滚动事件；先交付手动滚动版本 |
| 滚动拼接使用 Vision | 可选备选 | 现有项目已链接 Vision，但纯像素条带匹配更可控、可测试、无需模型/系统版本依赖；先自写算法，效果不够再评估 Vision 对齐 |

新增系统框架：

- `Package.swift` 的 Luma target 增加 `.linkedFramework("ScreenCaptureKit")`；
- `scripts/build-app.sh` 的 swiftc 调用增加 `-framework ScreenCaptureKit`。
- 不新增第三方 Swift Package。注意该脚本当前用 `Sources/Luma/*.swift` 通配编译，新文件保持放在 `Sources/Luma/` 顶层，不建子目录，避免改动打包脚本的源码收集逻辑。

## 5. 架构设计

### 5.1 组件划分

保持现有 AppDelegate 作为组合根，截图功能作为独立子系统，不侵入同步/传输/日历等模块：

| 组件 | 职责 | 形式 |
| --- | --- | --- |
| `ScreenshotController` | 截图会话状态机与总协调：检查权限、启动选择/编辑/滚动、单会话互斥、输出动作 | `@MainActor` 类，由 AppDelegate 持有 |
| `ScreenshotCaptureService` | 封装权限预检/请求、`SCShareableContent`、`SCScreenshotManager`、窗口/显示器捕获，返回 `CGImage`、窗口列表 | 独立服务，不涉及 UI |
| `ScreenshotOverlayCoordinator` | 管理每个显示器的覆盖窗、鼠标跟踪、选区状态、窗口命中与高亮、工具栏事件 | AppKit 控制器 + 覆盖视图 |
| `ScreenshotGeometry` | AppKit 屏幕坐标、Quartz 全局坐标、显示器内像素坐标互转；选区裁剪计算；缩放换算 | 纯函数 struct/enum，单测覆盖 |
| `ScreenshotEditorController` | 编辑窗生命周期、键盘命令、复制/保存/关闭，和 `ClipboardMonitor` 对接 | `@MainActor` 控制器 |
| `ScreenshotEditorView` / `AnnotationCanvasView` | SwiftUI 工具栏与壳 + AppKit 画布（`NSViewRepresentable`，参考现有 `JSONSyntaxEditor` 的 NSView 封装方式） | UI 层 |
| `AnnotationRenderer` | 共享的 CoreGraphics 绘制：底图 + 标注、预览与导出同一套绘制，马赛克处理 | 纯绘制逻辑 |
| `ScreenshotDocument` 等模型 | 截图底图、标注列表、样式、选择与撤销命令栈 | 值类型模型 |
| `ScrollCaptureController` | 滚动模式覆盖层、控制条、抓帧循环、进度与取消 | `@MainActor` 控制器 |
| `ScrollStitcher` | 帧间位移估计、重叠校验、sticky 条带处理、拼接与限额 | 纯逻辑，不依赖 AppKit/ScreenCaptureKit |
| `ScreenshotSettings` | 快捷键、完成后默认动作、保存目录、权限状态展示数据 | `ObservableObject`，UserDefaults 持久化 |
| `ScreenshotPluginView` | 启动器里的截图插件页（动作入口 + 权限/快捷键状态） | SwiftUI |

### 5.2 文件落点（均放在 Sources/Luma/ 顶层）

- 新增：`ScreenshotModels.swift`、`ScreenshotGeometry.swift`、`ScreenshotCaptureService.swift`、`ScreenshotOverlayCoordinator.swift`、`ScreenshotOverlayView.swift`、`ScreenshotEditorController.swift`、`ScreenshotEditorView.swift`、`AnnotationCanvasView.swift`、`AnnotationRenderer.swift`、`ScrollCaptureController.swift`、`ScrollStitcher.swift`、`ScreenshotSettings.swift`、`ScreenshotPluginView.swift`、`SettingsScreenshotSection.swift`
- 改动：
  - `AppDelegate.swift`：持有 `ScreenshotController` / `ScreenshotSettings`，注册截图快捷键（`HotKeyManager` 使用新的 identifier，如 2；关键词快捷键从 100 起），菜单栏增加截图子项；观察插件启停同步注册/注销。
  - `Plugin.swift`：增加 `Plugin.screenshot` 与 `CommandCatalog` 描述符（标题、图标、关键词）。
  - `PluginViews.swift`：`PluginDetailView` 增加 `.screenshot` 分支。
  - `LauncherView.swift`：把截图控制器和设置传给插件视图（如需）。
  - `SettingsModels.swift` / `SettingsView.swift` / 新增 `SettingsScreenshotSection.swift`：增加「截图设置」分区（插件设置分组）。
  - `ClipboardMonitor.swift`：新增截图图片复制接口（见 5.4）。
  - `Package.swift`、`scripts/build-app.sh`：`ScreenCaptureKit` 链接。
  - `README.md`：功能说明、权限说明、已知限制。

### 5.3 数据模型与坐标约定

```text
ScreenshotDocument
  image: CGImage            // 原始像素底图
  pixelSize: CGSize         // 像素尺寸
  scale: CGFloat            // 每逻辑点对应的像素数（Retina 通常 2，普通屏 1）
  annotations: [ScreenshotAnnotation]

ScreenshotAnnotation
  id: UUID
  kind: rectangle | ellipse | arrow | brush | text | mosaic
  geometry: 像素坐标（左上原点，相对于底图）
  style: color / lineWidth(逻辑点) / fontSize(逻辑点)
  text / points / mosaicRect 等 type-specific 数据
```

- 几何统一用**底图像素坐标、左上原点**，避免预览缩放与导出分辨率不一致；指针命中和编辑在视图坐标经过 view↔image 变换后落到像素坐标。
- 线宽、字号用逻辑点存储，渲染时乘以 `scale`，这样 Retina 截图和普通屏截图的视觉粗细一致，导出分辨率仍为原生像素。
- 撤销/重做 v1 保存标注数组快照（单张截图标注数量少，内存代价可忽略）；文字编辑中的临时状态不入栈。
- 截图文档只存在于当前会话内存，不写入磁盘；持久化的是用户主动保存的 PNG 与剪贴板历史条目。

### 5.4 与现有模块的集成

- **快捷键**：复用 `HotKeyManager` 与 `GlobalShortcut`。新增 `ScreenshotSettings` 存储 `Luma.screenshot.shortcut`；注册前检查与主快捷键/关键词快捷键是否冲突（或依赖 Carbon 注册失败），失败时保留原值并在设置中显示错误。截图插件停用时注销。
- **剪贴板历史**：复用 `ClipboardMonitor` 和现有图片条目、哈希去重、保留期与容量限制。新增接口（暂定 `copyCapturedImage(_ image: ClipboardImage)`）：
  1. 把 PNG 写入 `NSPasteboard.general`（`.png`），更新 `lastChangeCount`；
  2. 直接用 PNG 字节构造 `ClipboardImage` 插入条目并置顶，避免现有轮询读到系统重新编码的图片产生重复；
  3. 走现有 `enforceStorageLimit()` 与持久化队列。
  当前 `ClipboardMonitor.maximumCapturedImageBytes` 为 64 MB（外部剪贴板读取上限）。长截图可能超过这个体积，方案：截图直写路径不受该上限限制，但滚动截图的拼接高度上限（约 16,384 px）与 PNG 编码体积需要估算/限制；如仍超出存储预算，复制成功但历史记录可能被容量策略淘汰，这是可接受行为并在文档说明。
- **设置**：新增 `SettingsSection.screenshot`（归属 `.plugins`，标题「截图设置」），内容：
  - 截图快捷键录制（`ShortcutRecorder`）；
  - 完成后默认动作：复制到剪贴板 / 仅保存；
  - 保存默认位置（桌面 / 下载 / 上次使用目录）；
  - 屏幕录制权限状态 + 打开系统设置；
  - 滚动截图说明与高度上限提示（只读说明即可）。
  UserDefaults 键统一 `Luma.screenshot.*`；不修改配置导出格式，除非 review 要求把截图设置纳入导出（v1 不导出，属于本机 UI 偏好）。
- **菜单栏**：在 `buildStatusItem()` 菜单中增加「截图」子菜单；`updateStatusMenuTitles()` 更新快捷键展示。
- **本地化**：所有新文案使用 `L10n.text(中文, English)`，覆盖中英文。
- **无改动**：不修改同步协议、文件传输、Android/Windows 端、现有插件核心逻辑。

### 5.5 线程与内存

- 截屏调用、PNG 编码、滚动拼接放到后台任务/串行队列；主线程只做权限检查回调、窗口/UI、标注视图交互。所有 UI 状态更新回到 `@MainActor`。
- 抓帧采用单飞模式（上一帧未完成不启动下一次），避免队列堆积；滚动会话结束立即释放帧与流/定时器。
- 标注导出与剪贴板写入在后台完成 PNG 编码后再回主线程关窗/提示；超大图（长截图）编码期间按钮置为处理中，避免重复点击。
- 覆盖窗与编辑窗关闭时移除事件监听、释放 `CGImage`/`CGContext`、置空委托，防止循环引用。

### 5.6 错误处理与边界

- 权限被拒绝/运行中被撤销：捕获 API 报错或预检失败 → 提示授权引导，不崩溃、不无限重试。
- 无显示器/显示器睡眠/捕获过程中拔掉显示器：取消当前会话并关闭覆盖层。
- 窗口模式目标窗口被关闭：提示「窗口已关闭」并返回选择或结束。
- DRM/受保护内容或系统限制导致黑图：无法绕过，保留错误提示；不承诺截图受保护内容。
- 保存失败（磁盘/权限）：弹窗说明，保留编辑器与标注内容，允许重试或另选目录。
- 文字输入法组合态（marked text）不能被当作普通字符提交；编辑器失焦/切工具时先提交当前文字。
- 滚动截图低置信度/画面突变：暂停并提供继续/完成，不静默生成错位长图。
- 系统截图快捷键（`⌘⇧3/4/5`）不拦截、不修改；默认快捷键避开系统组合。

## 6. 测试与验收

### 6.1 自动化测试（Tests/LumaTests，Swift Testing）

- `ScreenshotGeometryTests`：Quartz/AppKit 坐标转换、负原点显示器、不同 backingScaleFactor、选区裁剪矩形、边界钳制。
- `ScreenshotModelsTests`：标注命中测试、移动/删除、撤销重做、坐标变换、逻辑点到像素换算。
- `ScreenshotSettingsTests`：快捷键/默认动作/目录的持久化与默认值（用测试用 UserDefaults suite，参考现有测试写法）。
- `ScrollStitcherTests`：用程序生成的合成长图模拟滚动帧：
  - 正常有重叠向下滚动；
  - 无重叠/大跳变 → 低置信度暂停；
  - 重复静态帧 → 不重复追加；
  - sticky 头/尾 → 不重复、不误删正文；
  - 达到高度上限自动停止；
  - 向上/横向滚动 → 停止并提示。
- `AnnotationRendererTests`：导出像素尺寸、Retina scale 下线宽/字号、马赛克区域不越界、PNG 编码有效。
- 现有测试必须继续通过（`./scripts/test-core.sh`）。

### 6.2 手工验收清单

- 权限：首次拒绝 → 引导 → 授权后恢复；已授权直接进入；撤销授权后触发有提示。
- 显示器：单屏 Retina、单屏 1x、双屏不同缩放、负坐标外接屏、Spaces/全屏应用、Stage Manager。
- 截图：区域拖动/手柄调整/方向键微调/取消；窗口高亮与捕获；全屏；覆盖层不进入截图；鼠标指针不进入截图。
- 编辑器：六种标注工具、中文输入法文字、撤销重做、移动/删除、颜色/线宽、长截图滚动查看、复制/保存、取消；导出尺寸与颜色与底图一致。
- 滚动截图：至少 6 类应用（Safari、Chrome、Finder、备忘录、预览、一个 Electron 应用）；固定头尾、懒加载、向上滚动、达到上限、取消/重来。
- 剪贴板：复制后系统剪贴板得到 PNG、Luma 剪贴板历史立即出现且不重复、重启后仍在、容量限制与保留策略正常。
- 性能目标：已授权时快捷键到覆盖层出现 < 100 ms；静态区域截图 < 250 ms；普通 4K 截图「复制」< 200 ms；滚动抓帧期间主线程无明显卡顿（具体阈值以真机测量为准）。

## 7. 里程碑与工作量

| 阶段 | 内容 | 估算 |
| --- | --- | --- |
| M0 底座 | 权限流程、ScreenCaptureKit 封装、几何工具、框架链接 | 3–4 人日 |
| M1 选择与入口 | 区域/窗口/全屏覆盖层、悬浮工具栏、快捷键、插件页、菜单栏 | 4–6 人日 |
| M2 标注编辑 | 编辑窗、画布与六种标注、文字输入法、马赛克、撤销重做、导出、剪贴板/保存 | 6–8 人日 |
| M3 滚动截图 | 非激活控制条与抓帧循环、ScrollStitcher、sticky 处理、测试 | 4–7 人日 |
| M4 收尾 | 设置页、本地化、自动化测试、兼容性验收、README 与打包验证 | 2–3 人日 |
| **合计** | **含滚动截图完整版** | **约 17–26 人日** |

建议拆分交付：

1. **P0（约 8–12 人日）**：区域框选 + 基础标注（矩形/箭头/文字/画笔）+ 复制/保存 + 快捷键 + 权限引导。先可用。
2. **P1**：窗口/全屏、完整标注（椭圆/马赛克/选择移动/撤销）、插件页与设置、剪贴板历史集成。
3. **P2**：滚动截图（手动模式 + 拼接 + Beta 标识与已知限制），根据 P0/P1 实际体验再决定是否值得投入自动滚动。

## 8. 待 review 确认的决策

1. **是否作为内置插件**：本方案按「可停用的内置插件 + 插件页入口」设计；若希望截图始终常驻、不受插件开关影响，可改为独立系统功能（设置放在「应用设置」）。
2. **滚动截图策略**：采用「手动滚动 + 自动拼接」（推荐）；自动模拟滚动列为后续可选，需要辅助功能权限和更多兼容性投入。
3. **默认快捷键**：建议 `⌃⇧A`，是否与其他应用/个人习惯冲突需确认。
4. **默认完成后动作**：建议默认复制到剪贴板并关闭编辑窗；是否希望默认弹出保存面板或自动另存到固定目录。
5. **长截图上限**：建议 16,384 px 高度上限（先到先停），是否接受或希望用磁盘临时文件+分段导出替代。
6. **标注范围**：v1 只做六种标注 + 选择/移动/删除；高亮笔、序号、裁剪/旋转、贴图置顶是否必须进入首版。
7. **跨屏选区**：v1 限制在单个显示器内；是否有多屏跨区截图需求（实现成本明显上升）。

## 9. 已知限制（将写入 README）

- 滚动截图依赖固定区域与手动向下滚动；懒加载/虚拟列表/动画/横向或向上滚动可能无法拼接，检测到异常会暂停而不是保证结果。
- 截图使用屏幕录制权限；未授权时只能看引导，不能截图；切换签名身份后可能需要重新授权。
- 受系统保护（DRM）的窗口可能截到黑屏，无法解决。
- 长截图会增加剪贴板历史存储占用，可能触发既有容量淘汰；建议重要长图另存为文件。
- 不支持 OCR、翻译、录屏、贴图置顶；Android/Windows 端不在本期范围。
