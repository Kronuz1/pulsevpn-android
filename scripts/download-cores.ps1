$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

$singboxVersion = '1.14.9'
$hevVersion = '2.21.0'

$jniDir = Join-Path $root 'app\src\main\jniLibs\arm64-v8a'
$libsDir = Join-Path $root 'app\libs'
New-Item -ItemType Directory -Force -Path $jniDir, $libsDir | Out-Null

# 1. sing-box android-arm64 -> libsingbox.so
$sbTarget = Join-Path $jniDir 'libsingbox.so'
if (-not (Test-Path $sbTarget)) {
    Write-Host "Downloading sing-box v$singboxVersion (android-arm64)..."
    $url = "https://github.com/SagerNet/sing-box/releases/download/v$singboxVersion/sing-box-$singboxVersion-android-arm64.tar.gz"
    $tmpTar = Join-Path $env:TEMP "sing-box-$singboxVersion-android-arm64.tar.gz"
    $tmpExtract = Join-Path $env:TEMP "sing-box-$singboxVersion-extract"
    Invoke-WebRequest -Uri $url -OutFile $tmpTar -UseBasicParsing
    if (Test-Path $tmpExtract) { Remove-Item -Recurse -Force $tmpExtract }
    New-Item -ItemType Directory -Force -Path $tmpExtract | Out-Null
    tar -xzf $tmpTar -C $tmpExtract
    $bin = Get-ChildItem $tmpExtract -Recurse -Filter 'sing-box' | Select-Object -First 1
    if (-not $bin) { throw 'sing-box binary not found in archive' }
    Copy-Item -Force $bin.FullName $sbTarget
    Remove-Item -Force $tmpTar -ErrorAction SilentlyContinue
    Remove-Item -Recurse -Force $tmpExtract -ErrorAction SilentlyContinue
    $llvmStrip = Get-Command llvm-strip -ErrorAction SilentlyContinue
    if ($llvmStrip) {
        & $llvmStrip.Source --strip-all $sbTarget
    } else {
        Write-Warning "llvm-strip not found in PATH; libsingbox.so will keep debug symbols."
    }
    Write-Host "Saved $sbTarget"
} else {
    Write-Host "libsingbox.so already exists, skipping."
}

# 2. hev-socks5-tunnel AAR
$hevTarget = Join-Path $libsDir 'hev-socks5-tunnel.aar'
if (-not (Test-Path $hevTarget)) {
    Write-Host "Downloading hev-socks5-tunnel v$hevVersion..."
    $hevUrl = "https://github.com/heiher/hev-socks5-tunnel/releases/download/$hevVersion/hev-socks5-tunnel.aar"
    Invoke-WebRequest -Uri $hevUrl -OutFile $hevTarget -UseBasicParsing
    Write-Host "Saved $hevTarget"
} else {
    Write-Host "hev-socks5-tunnel.aar already exists, skipping."
}

Write-Host 'Done! Native cores are ready.'
