#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SINGBOX_VERSION="1.14.9"
HEV_VERSION="2.21.0"

JNI_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
LIBS_DIR="$ROOT_DIR/app/libs"
mkdir -p "$JNI_DIR" "$LIBS_DIR"

if [[ ! -f "$JNI_DIR/libsingbox.so" ]]; then
  echo "Downloading sing-box v${SINGBOX_VERSION} (android-arm64)..."
  TMP_DIR="$(mktemp -d)"
  curl -fL "https://github.com/SagerNet/sing-box/releases/download/v${SINGBOX_VERSION}/sing-box-${SINGBOX_VERSION}-android-arm64.tar.gz" -o "$TMP_DIR/sb.tar.gz"
  tar -xzf "$TMP_DIR/sb.tar.gz" -C "$TMP_DIR"
  cp "$(find "$TMP_DIR" -name sing-box -type f | head -n 1)" "$JNI_DIR/libsingbox.so"
  rm -rf "$TMP_DIR"
  if command -v llvm-strip >/dev/null 2>&1; then
    llvm-strip --strip-all "$JNI_DIR/libsingbox.so" || true
  elif command -v aarch64-linux-gnu-strip >/dev/null 2>&1; then
    aarch64-linux-gnu-strip --strip-all "$JNI_DIR/libsingbox.so" || true
  else
    echo "WARN: strip tool not found; libsingbox.so will keep debug symbols" >&2
  fi
fi

if [[ ! -f "$LIBS_DIR/hev-socks5-tunnel.aar" ]]; then
  echo "Downloading hev-socks5-tunnel v${HEV_VERSION}..."
  curl -fL "https://github.com/heiher/hev-socks5-tunnel/releases/download/${HEV_VERSION}/hev-socks5-tunnel.aar" -o "$LIBS_DIR/hev-socks5-tunnel.aar"
fi

echo "Done! Native cores are ready."
