#!/usr/bin/env bash
# Builds android-app/build/droidpod.apk: Gradle (build.gradle) compiles and
# packages the app with the managed browser's engine, and apksigner signs it.
#
# Environment (all optional):
#   ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location
#   JAVA_HOME                         JDK 25 or newer; one is looked for if it
#                                     is unset or names an older JDK
#   GRADLE_BIN                        Gradle 9.7.1 or newer; without it the
#                                     wrapper (gradlew) downloads that version
#   TARGET_ABI                        arm64-v8a (default), armeabi-v7a or x86_64;
#                                     must match the libtsfunnel.so build
#   KEYSTORE_PATH, KEYSTORE_PASS,     release signing key; without KEYSTORE_PATH
#   KEY_ALIAS, KEY_PASS               the APK is signed with a local debug key
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/.." && pwd)"
BUILD="$DIR/build"
APK="$BUILD/droidpod.apk"
# Updater.java refuses anything larger, so a phone could never update to it.
MAX_APK_BYTES=$((300 * 1024 * 1024))

# shellcheck source=android-app/gradle-env.sh
. "$DIR/gradle-env.sh"
for tool in aapt2 apksigner; do
  [ -x "$BUILD_TOOLS/$tool" ] || die "$BUILD_TOOLS/$tool is missing."
done

# ---- What to build -----------------------------------------------------------
export TARGET_ABI="${TARGET_ABI:-arm64-v8a}"
case "$TARGET_ABI" in
  arm64-v8a|armeabi-v7a|x86_64) ;;
  *) die "TARGET_ABI must be arm64-v8a, armeabi-v7a or x86_64 (got: $TARGET_ABI)." ;;
esac

TSBIN="$ROOT/tsfunnel/libtsfunnel.so"
[ -f "$TSBIN" ] || die "$TSBIN not found. Build it first:
  arm64-v8a:   (cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  armeabi-v7a: (cd tsfunnel && CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  x86_64:      (cd tsfunnel && CGO_ENABLED=1 GOOS=android GOARCH=amd64 CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/x86_64-linux-android28-clang go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  then re-run this script with TARGET_ABI=$TARGET_ABI"

if [ -n "${KEYSTORE_PATH:-}" ]; then
  [ -f "$KEYSTORE_PATH" ] || die "KEYSTORE_PATH=$KEYSTORE_PATH does not exist."
  [ -n "${KEYSTORE_PASS:-}" ] || die "KEYSTORE_PASS is required with KEYSTORE_PATH."
  [ -n "${KEY_ALIAS:-}" ] || die "KEY_ALIAS is required with KEYSTORE_PATH."
fi

# ---- Build ---------------------------------------------------------------------
# A failed build leaves no APK of an earlier one behind.
UNSIGNED="$BUILD/outputs/apk/release/droidpod-release-unsigned.apk"
rm -f "$APK" "$APK.idsig" "$UNSIGNED"
echo "[1/2] gradle..."
# tsfunnelLibrary comes first: it checks that libtsfunnel.so is for TARGET_ABI.
run_gradle tsfunnelLibrary assembleRelease || die "The Gradle build failed; the reason is above."
[ -f "$UNSIGNED" ] || die "Gradle did not write $UNSIGNED."

# ---- Sign ----------------------------------------------------------------------
echo "[2/2] sign..."
if [ -n "${KEYSTORE_PATH:-}" ]; then
  export KEYSTORE_PASS
  export KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"
  SIGNED_WITH="release key \"$KEY_ALIAS\""
  KEYSTORE="$KEYSTORE_PATH"
else
  # A debug key that exists only on this machine. An APK signed with it can
  # only be updated by APKs built here, so keep the file around.
  KEYSTORE="$DIR/debug.keystore"
  export KEYSTORE_PASS=android
  export KEY_PASS=android
  KEY_ALIAS=debug
  if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -alias debug \
      -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=DroidPod Debug,O=DroidPod,C=US" >/dev/null 2>&1 \
      || die "Could not create $KEYSTORE."
  fi
  SIGNED_WITH="local debug key"
fi
# apksigner loads a native library, which JDK 25 warns about unless told it may.
apksigner() {
  "$BUILD_TOOLS/apksigner" -J-enable-native-access=ALL-UNNAMED "$@"
}
# Passwords travel through the environment, not the command line, so they do
# not show up in process listings or CI logs.
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASS --key-pass env:KEY_PASS \
  --out "$APK" "$UNSIGNED"
apksigner verify "$APK"

SIZE="$(wc -c < "$APK" | tr -d '[:space:]')"
if [ "$SIZE" -gt "$MAX_APK_BYTES" ]; then
  mv "$APK" "$BUILD/droidpod-too-large.apk"
  die "The APK has $SIZE bytes; DroidPod's updater refuses more than $MAX_APK_BYTES."
fi

echo "Built $APK ($TARGET_ABI, $SIZE bytes, signed with $SIGNED_WITH)"
ls -lh "$APK"
