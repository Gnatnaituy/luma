#!/bin/zsh
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BUILD_ROOT="$PROJECT_DIR/.build"
APP_DIR="$PROJECT_DIR/dist/Luma.build"
EXECUTABLE="$BUILD_ROOT/release/Luma"
BUILD_NUMBER="$(date -u +%Y%m%d%H%M%S)"

export CLANG_MODULE_CACHE_PATH="$BUILD_ROOT/ModuleCache"
mkdir -p "$CLANG_MODULE_CACHE_PATH" "$BUILD_ROOT/release"

SOURCE_FILES=("$PROJECT_DIR"/Sources/Luma/*.swift)

# 默认只编本机架构；`--universal` 同时编 arm64 与 x86_64 再合成通用二进制，
# 供发布用的 DMG 使用（Intel 机器也能跑）。
ARCHS=(arm64)
if [[ "${1:-}" == "--universal" ]]; then
  ARCHS=(arm64 x86_64)
fi

# 可选签名身份：默认 ad-hoc "-"；发布/公证时传入 Developer ID Application 身份，
# 例如 SIGN_IDENTITY="Developer ID Application: Your Name (TEAMID)"。
# 未设置或为空时保持原有的 ad-hoc 本地构建行为。
SIGN_IDENTITY="${SIGN_IDENTITY:--}"

# 默认 SDK 的 SwiftUI 需要 Xcode 才有的宏插件时，回退到仍以属性包装器实现这些
# 属性的已安装 SDK（详见 scripts/select-sdk.sh）。装了 Xcode 时这里为空。
SDK_PATH="$("$PROJECT_DIR/scripts/select-sdk.sh" || true)"
SDK_ARGS=()
if [[ -n "$SDK_PATH" ]]; then
  SDK_ARGS=(-sdk "$SDK_PATH")
  echo "note: building with $SDK_PATH" >&2
fi

SLICES=()
for arch in "${ARCHS[@]}"; do
  slice="$BUILD_ROOT/release/Luma-$arch"
  swiftc \
    -parse-as-library \
    -swift-version 5 \
    -O \
    -target "$arch-apple-macosx14.4" \
    "${SDK_ARGS[@]}" \
    -framework AppKit \
    -framework SwiftUI \
    -framework Carbon \
    -framework CryptoKit \
    -framework Security \
    -framework ServiceManagement \
    -framework Translation \
    -framework Vision \
    "${SOURCE_FILES[@]}" \
    -o "$slice"
  SLICES+=("$slice")
done

if (( ${#SLICES[@]} > 1 )); then
  lipo -create "${SLICES[@]}" -output "$EXECUTABLE"
else
  cp "${SLICES[1]}" "$EXECUTABLE"
fi

mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"
cp "$EXECUTABLE" "$APP_DIR/Contents/MacOS/Luma"
cp "$PROJECT_DIR/Resources/Info.plist" "$APP_DIR/Contents/Info.plist"
/usr/libexec/PlistBuddy -c "Set :CFBundleVersion $BUILD_NUMBER" "$APP_DIR/Contents/Info.plist"
cp "$PROJECT_DIR/Resources/Luma.icns" "$APP_DIR/Contents/Resources/Luma.icns"
# 节假日数据资源：可被日历菜单的「更新节假日数据」覆盖（覆盖文件写在 Application Support）。
cp "$PROJECT_DIR/Resources/holidays.json" "$APP_DIR/Contents/Resources/holidays.json"
chmod +x "$APP_DIR/Contents/MacOS/Luma"

# 签名：
# · ad-hoc（默认）：保留固定的 designated requirement，让重新编译后的 App 仍能匹配
#   之前的 macOS TCC 权限；--deep 仅在这个本地流程保留，行为与之前完全一致。
# · Developer ID（发布/公证）：不覆盖 designated requirement，由证书与 identifier 自动
#   生成，TCC 权限随开发者身份稳定；同时启用 hardened runtime 与安全时间戳，这是
#   notarytool 公证的硬性要求。bundle 内没有嵌套代码，不需要 --deep。
if [[ "$SIGN_IDENTITY" == "-" ]]; then
  codesign \
    --force \
    --deep \
    --sign - \
    --requirements '=designated => identifier "app.luma.launcher"' \
    "$APP_DIR"
else
  echo "note: signing with $SIGN_IDENTITY (hardened runtime + timestamp)" >&2
  codesign \
    --force \
    --options runtime \
    --timestamp \
    --sign "$SIGN_IDENTITY" \
    "$APP_DIR"
fi

echo "$APP_DIR"
