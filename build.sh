#!/bin/bash
# Quest Voice Box — manual build-tools pipeline (no Gradle needed).
# Native lib built with the NDK clang directly (arm64-v8a only).
#
# Environment:
#   ANDROID_HOME   Android SDK root (build-tools 34.0.0 + platform android-34)
#   ANDROID_NDK_HOME (or NDK_HOME)  NDK root (developed against r27c)
#   KEYSTORE       signing keystore (default: ~/.android/debug.keystore,
#                  password "android" via KEYSTORE_PASS)
set -euo pipefail

cd "$(dirname "$0")"

: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK root}"
NDK="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
: "${NDK:?Set ANDROID_NDK_HOME (or NDK_HOME) to your NDK root}"
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"

BT="$ANDROID_HOME/build-tools/34.0.0"
AJAR="$ANDROID_HOME/platforms/android-34/android.jar"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
SRC=app/src/main
BUILD=build
OUT=QuestVoiceBox.apk

rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/gen" "$BUILD/native"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/gen" "$BUILD/native/lib/arm64-v8a"

echo "== native: libqvbpcm.so (TinyALSA + JNI, arm64) =="
"$CLANG" -O2 -fPIC -shared -Wall \
    -I"$SRC/cpp/tinyalsa/include" \
    "$SRC/cpp/gadget_pcm.c" \
    "$SRC/cpp/tinyalsa/src/pcm.c" \
    "$SRC/cpp/tinyalsa/src/mixer.c" \
    "$SRC/cpp/tinyalsa/src/limits.c" \
    "$SRC/cpp/tinyalsa/src/pcm_hw.c" \
    "$SRC/cpp/tinyalsa/src/pcm_plugin.c" \
    "$SRC/cpp/tinyalsa/src/mixer_hw.c" \
    "$SRC/cpp/tinyalsa/src/mixer_plugin.c" \
    "$SRC/cpp/tinyalsa/src/snd_card_plugin.c" \
    -llog -ldl \
    -o "$BUILD/native/lib/arm64-v8a/libqvbpcm.so"
"$STRIP" "$BUILD/native/lib/arm64-v8a/libqvbpcm.so"
ls -la "$BUILD/native/lib/arm64-v8a/"

echo "== aapt: package resources + generate R.java =="
"$BT/aapt" package -f \
    -M "$SRC/AndroidManifest.xml" \
    -S "$SRC/res" \
    -I "$AJAR" \
    -J "$BUILD/gen" \
    -F "$BUILD/unsigned.apk"

echo "== javac =="
javac -encoding UTF-8 --release 8 -cp "$AJAR" -d "$BUILD/classes" \
    $(find "$SRC/java" "$BUILD/gen" -name '*.java')

echo "== d8 =="
"$BT/d8" --min-api 26 --lib "$AJAR" --output "$BUILD/dex" \
    $(find "$BUILD/classes" -name '*.class')

echo "== add classes.dex + native lib =="
cp "$BUILD/unsigned.apk" "$BUILD/staged.apk"
( cd "$BUILD/dex" && "$BT/aapt" add ../staged.apk classes.dex >/dev/null )
( cd "$BUILD/native" && "$BT/aapt" add ../staged.apk lib/arm64-v8a/libqvbpcm.so >/dev/null )

echo "== zipalign + sign =="
"$BT/zipalign" -f 4 "$BUILD/staged.apk" "$BUILD/aligned.apk"
"$BT/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
    --out "$OUT" "$BUILD/aligned.apk"

echo "== verify =="
"$BT/apksigner" verify --print-certs "$OUT"
"$BT/aapt" dump badging "$OUT" | head -6
"$BT/aapt" list "$OUT"
ls -la "$OUT"
