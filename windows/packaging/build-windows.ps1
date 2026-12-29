param(
    [ValidateSet("x64", "arm64")]
    [string]$Arch = "x64"
)

$ErrorActionPreference = "Stop"

$target = if ($Arch -eq "arm64") { "aarch64-pc-windows-msvc" } else { "x86_64-pc-windows-msvc" }
$root = Split-Path -Parent $PSScriptRoot
$dest = Join-Path $root "dist\windows-$Arch"

Push-Location $root
try {
    # CPUI 的 release 构建需要 Windows SDK 中的 fxc.exe；请从
    # “x64 Native Tools Command Prompt for VS”或“ARM64 Native Tools Command Prompt”运行。
    cargo build -p luma-app --release --target $target
    if ($LASTEXITCODE -ne 0) {
        throw "cargo build failed with exit code $LASTEXITCODE"
    }

    New-Item -ItemType Directory -Force -Path $dest | Out-Null
    Copy-Item (Join-Path $root "target\$target\release\luma.exe") $dest -Force
    Copy-Item (Join-Path $root "README.md") $dest -Force
    Write-Host "Luma for Windows ($Arch) -> $dest\luma.exe"
}
finally {
    Pop-Location
}
