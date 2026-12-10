#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=build/guest
mkdir -p "$OUT"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -g -Wall -fobjc-arc \
  -framework Foundation -framework CoreFoundation \
  guest/ipabox-daemon/ipabox-daemon.m -o "$OUT/ipabox-daemon"
rm -rf "$OUT/ipabox-daemon.dSYM"
codesign -f -s - --entitlements guest/ipabox-daemon/entitlements.plist "$OUT/ipabox-daemon" 2>/dev/null || true
ls -l "$OUT/ipabox-daemon"