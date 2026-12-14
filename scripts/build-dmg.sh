#!/bin/zsh
# 打出可直接分发的 DMG：通用二进制 + 拖进「应用程序」的安装布局。
# 版本号取自 Resources/Info.plist 的 CFBundleShortVersionString。
#
# 两种模式：
# · 默认（未设置 NOTARY_PROFILE）：ad-hoc 签名、无需开发者证书；安装说明里附带 Gatekeeper
#   放行方法，行为与安装说明保持原样。
# · 公证（设置 NOTARY_PROFILE，并提供 Developer ID 的 SIGN_IDENTITY）：用 Developer ID 签名
#   App 与 DMG，提交 Apple 公证并把公证书 staple 到 DMG 上，用户首次打开无需手动放行。
#   需要本机已安装 Xcode、已登录 Apple 开发者账号，并在钥匙串里存好 notarytool profile：
#     xcrun notarytool store-credentials luma-notary --apple-id ... --team-id ... --password ...
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_DIR"

VERSION="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$PROJECT_DIR/Resources/Info.plist")"
APP_DIR="$PROJECT_DIR/dist/Luma.build"
STAGING="$PROJECT_DIR/dist/dmg-staging"
DMG="$PROJECT_DIR/dist/Luma-$VERSION.dmg"

NOTARY_PROFILE="${NOTARY_PROFILE:-}"
SIGN_IDENTITY="${SIGN_IDENTITY:-}"

# 公证模式的前置检查放在构建之前：缺签名身份或工具链时立刻失败，不浪费一次通用编译。
if [[ -n "$NOTARY_PROFILE" ]]; then
  if [[ -z "$SIGN_IDENTITY" || "$SIGN_IDENTITY" == "-" ]]; then
    cat >&2 <<'MSG'
error: 设置 NOTARY_PROFILE 时必须同时提供 Developer ID 签名身份 SIGN_IDENTITY。
       示例：
         SIGN_IDENTITY="Developer ID Application: Your Name (TEAMID)" \
         NOTARY_PROFILE=luma-notary \
         ./scripts/build-dmg.sh
MSG
    exit 1
  fi
  if [[ "$SIGN_IDENTITY" != "Developer ID Application"* ]]; then
    cat >&2 <<MSG
error: 公证需要 Developer ID Application 签名身份，当前 SIGN_IDENTITY="$SIGN_IDENTITY"。
       请先在钥匙串中安装 Developer ID Application 证书，再传入完整身份名。
MSG
    exit 1
  fi
  for tool in notarytool stapler; do
    if ! xcrun --find "$tool" >/dev/null 2>&1; then
      echo "error: 找不到 xcrun $tool；公证需要安装 Xcode 并登录 Apple 开发者账号。" >&2
      exit 1
    fi
  done
fi

if [[ -n "$NOTARY_PROFILE" ]]; then
  # 通过环境变量传给 build-app.sh：用 Developer ID 签名（hardened runtime + timestamp）。
  export SIGN_IDENTITY
  "$PROJECT_DIR/scripts/build-app.sh" --universal >/dev/null
else
  # 未设置 NOTARY_PROFILE：保持原有 ad-hoc 流程，忽略外部 SIGN_IDENTITY，
  # 确保无证书环境下始终产出与安装说明一致的 ad-hoc DMG。
  SIGN_IDENTITY="-" "$PROJECT_DIR/scripts/build-app.sh" --universal >/dev/null
fi

rm -rf "$STAGING"
mkdir -p "$STAGING"
# ditto 而不是 cp -R：保留 bundle 内的代码签名与扩展属性。
ditto "$APP_DIR" "$STAGING/Luma.app"
ln -s /Applications "$STAGING/Applications"

if [[ -n "$NOTARY_PROFILE" ]]; then
  # 已用 Developer ID 签名并公证：用户正常拖入「应用程序」即可，不需要手动绕过 Gatekeeper。
  cat > "$STAGING/安装说明.txt" <<'TXT'
Luma 安装说明
=============

1. 把 Luma.app 拖到右侧的「应用程序」文件夹。

2. 首次打开时 macOS 会自动验证开发者签名与公证，通过后即可正常启动。

3. Luma 是常驻菜单栏的应用（不会出现在 Dock 里），
   默认快捷键 ⌥Space 唤起，菜单栏图标里可以退出。

系统要求：macOS 14.4 或更高版本，Apple 芯片与 Intel 均可。
TXT
else
  # 应用只做了 ad-hoc 签名（没有 Apple 开发者证书，无法公证），从浏览器下载后
  # 会被 Gatekeeper 拦下。把绕过办法放在盘里，用户不必回发布页找。
  cat > "$STAGING/安装说明.txt" <<'TXT'
Luma 安装说明
=============

1. 把 Luma.app 拖到右侧的「应用程序」文件夹。

2. 第一次打开会被 macOS 拦下，提示「无法验证开发者」或「已损坏」。
   Luma 没有 Apple 开发者签名，这是预期行为，不是文件损坏。

   任选一种方式放行：

   · 在「应用程序」中右键点击 Luma，选择「打开」，再在弹窗里点「打开」。
     之后双击即可正常启动。

   · 或者打开「终端」执行：
     xattr -dr com.apple.quarantine /Applications/Luma.app

3. Luma 是常驻菜单栏的应用（不会出现在 Dock 里），
   默认快捷键 ⌥Space 唤起，菜单栏图标里可以退出。

系统要求：macOS 14.4 或更高版本，Apple 芯片与 Intel 均可。
TXT
fi

rm -f "$DMG"
hdiutil create \
  -volname "Luma $VERSION" \
  -srcfolder "$STAGING" \
  -format UDZO \
  -ov \
  "$DMG" >/dev/null

rm -rf "$STAGING"

if [[ -n "$NOTARY_PROFILE" ]]; then
  # 先用同一个 Developer ID 身份给 DMG 签名，再提交公证；通过后把公证书 staple 到
  # DMG 上，用户离线打开 DMG 时也能通过 Gatekeeper 校验。
  codesign --force --sign "$SIGN_IDENTITY" --timestamp "$DMG" >&2
  echo "note: 正在提交 Apple 公证（keychain profile: $NOTARY_PROFILE），通常需要几分钟…" >&2
  xcrun notarytool submit "$DMG" --keychain-profile "$NOTARY_PROFILE" --wait >&2
  xcrun stapler staple "$DMG" >&2
  xcrun stapler validate "$DMG" >&2
fi

echo "$DMG"
