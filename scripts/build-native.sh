#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "$0")/.."
NDK="${ANDROID_NDK:-/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$BIN/aarch64-linux-android29-clang"
STRIP="$BIN/llvm-strip"
OUT="build/native"
mkdir -p "$OUT"
"$BIN/aarch64-linux-android26-clang" -Os -Wall -Wextra -Werror -shared -fPIC -Wl,-z,max-page-size=16384 -s \
  -o "$OUT/libipaboxfiles.so" app/jni/files.c

"$CC" -O2 -Wall -Wextra -Werror -shared -fPIC -o "$OUT/libipaboxpanel.unstripped.so" app/jni/display.c \
  -landroid -lnativewindow -llog -ldl
"$CC" -O2 -Wall -Wextra -Werror -fPIE -pie -o "$OUT/libipaboxrelay.unstripped.so" app/jni/display_relay.c

"$STRIP" -o "$OUT/libipaboxpanel.so" "$OUT/libipaboxpanel.unstripped.so"
"$STRIP" -o "$OUT/libipaboxrelay.so" "$OUT/libipaboxrelay.unstripped.so"
rm -f "$OUT/libipaboxpanel.unstripped.so" "$OUT/libipaboxrelay.unstripped.so"
file "$OUT/libipaboxpanel.so" "$OUT/libipaboxrelay.so"
ls -la "$OUT"
