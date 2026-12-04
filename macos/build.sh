#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
app="dist/剪贴匣.app"
mkdir -p "$app/Contents/MacOS"
cp macos/Info.plist "$app/Contents/Info.plist"
xcrun swiftc -swift-version 6 -parse-as-library -O \
  -target "$(uname -m)-apple-macosx14.0" \
  macos/ClipboardVault.swift -o "$app/Contents/MacOS/ClipboardVault"
codesign --force --sign - "$app"
