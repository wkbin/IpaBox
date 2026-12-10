#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=build/guest
mkdir -p "$OUT"

if [[ "$(uname -s)" == "Darwin" ]] && command -v xcrun >/dev/null 2>&1; then
  xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -std=c99 -O2 -Wall -Wextra -fblocks \
    -framework Foundation -framework CoreFoundation \
    guest/ipabox-daemon/ipabox-daemon.c -o "$OUT/ipabox-daemon"
  rm -rf "$OUT/ipabox-daemon.dSYM"
  codesign -f -s - --entitlements guest/ipabox-daemon/entitlements.plist "$OUT/ipabox-daemon" 2>/dev/null || true
else
  NDK_DIR="${ANDROID_NDK:-/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29}"
  BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
  CLANG="${BIN}/clang"
  LD64="${BIN}/ld64.lld"
  if [[ ! -x "$CLANG" || ! -x "$LD64" ]]; then
    echo "Missing NDK clang/ld64.lld under $BIN (set ANDROID_NDK)" >&2
    exit 1
  fi
  OBJ="$OUT/ipabox-daemon.o"
  STUBS="guest/ipabox-daemon/stubs"
  "$CLANG" -target arm64-apple-ios17.0 -std=c99 -ffreestanding -O2 -Wall -Wextra -fblocks \
    -c guest/ipabox-daemon/ipabox-daemon.c -o "$OBJ"
  "$LD64" -arch arm64 -platform_version ios 17.0.0 27.2.0 \
    -execute -adhoc_codesign -o "$OUT/ipabox-daemon" "$OBJ" \
    "$STUBS/libSystem.B.tbd" "$STUBS/libobjc.A.tbd" \
    "$STUBS/CoreFoundation.tbd" "$STUBS/Foundation.tbd"
  rm -f "$OBJ"
  python3 scripts/codesign-macho.py "$OUT/ipabox-daemon" guest/ipabox-daemon/entitlements.plist ipabox-daemon
fi

ls -l "$OUT/ipabox-daemon"
