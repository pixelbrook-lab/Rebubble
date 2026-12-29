#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$ROOT/build"
OUT_DIR="$ROOT/dist"

: "${JAVA_HOME:?Please set JAVA_HOME (JDK 11+)}"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
: "${ANDROID_HOME:?Please set ANDROID_HOME or ANDROID_SDK_ROOT}"
: "${LIBXPOSED_API_JAR:?Please set LIBXPOSED_API_JAR to libxposed api-101/102 jar path}"

BUILD_TOOLS_VER="${ANDROID_BUILD_TOOLS:-$(ls -1 "$ANDROID_HOME/build-tools" | sort -V | tail -n 1)}"
if [ -n "${ANDROID_PLATFORM:-}" ]; then
  PLATFORM_VER="$ANDROID_PLATFORM"
elif [ -d "$ANDROID_HOME/platforms/android-36" ]; then
  PLATFORM_VER="android-36"
else
  PLATFORM_VER="$(ls -1 "$ANDROID_HOME/platforms" | sort -V | tail -n 1)"
fi
BUILD_TOOLS="$ANDROID_HOME/build-tools/$BUILD_TOOLS_VER"
ANDROID_JAR="$ANDROID_HOME/platforms/$PLATFORM_VER/android.jar"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/stubs" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/res_flat" "$OUT_DIR"

echo "[1/6] Compiling compileOnly legacy Xposed stubs..."
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 11 -d "$BUILD_DIR/stubs" \
  $(find "$ROOT/src/compileOnly/java" -name '*.java')

echo "[2/6] Compiling module Java sources..."
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 11 \
  -cp "$ANDROID_JAR:$LIBXPOSED_API_JAR:$BUILD_DIR/stubs" \
  -d "$BUILD_DIR/classes" \
  $(find "$ROOT/src/main/java" -name '*.java')

echo "[3/6] Running d8..."
"$BUILD_TOOLS/d8" --release --min-api 33 \
  --lib "$ANDROID_JAR" \
  --classpath "$LIBXPOSED_API_JAR" \
  --classpath "$BUILD_DIR/stubs" \
  --output "$BUILD_DIR/dex" \
  $(find "$BUILD_DIR/classes" -name '*.class')

echo "[4/6] Compiling resources & linking base APK with aapt2..."
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/src/main/res" -o "$BUILD_DIR/res_flat/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -o "$BUILD_DIR/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/src/main/AndroidManifest.xml" \
  --min-sdk-version 33 \
  --target-sdk-version 36 \
  "$BUILD_DIR/res_flat/res.zip"

echo "[5/6] Packaging classes.dex, META-INF/xposed/* & assets/xposed_init..."
python3 - "$BUILD_DIR/unsigned.apk" "$ROOT" "$BUILD_DIR/dex/classes.dex" <<'PY'
import sys, os, zipfile
apk, root, dex = sys.argv[1:4]
with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
    for fn in ("module.prop", "java_init.list", "scope.list"):
        z.write(os.path.join(root, "src", "main", "resources", "META-INF", "xposed", fn), f"META-INF/xposed/{fn}")
    z.write(os.path.join(root, "src", "main", "assets", "xposed_init"), "assets/xposed_init")
PY

"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

echo "[6/6] Signing APK..."
KEYSTORE="${KEYSTORE_PATH:-}"
KEY_ALIAS="${KEY_ALIAS:-rebubble}"
STORE_PASS="${KEYSTORE_PASS:-}"
KEY_PASS="${KEY_PASS:-$STORE_PASS}"

if [ -z "$KEYSTORE" ]; then
  KEYSTORE="$BUILD_DIR/debug.p12"
  KEY_ALIAS="androiddebugkey"
  STORE_PASS="android"
  KEY_PASS="android"
  "$JAVA_HOME/bin/keytool" -genkeypair -noprompt \
    -keystore "$KEYSTORE" -storetype PKCS12 \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -dname "CN=Android Debug, O=Android, C=US"
fi

FINAL_APK="$OUT_DIR/${APK_NAME:-Rebubble-v1.0.0.apk}"
"$BUILD_TOOLS/apksigner" sign \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$FINAL_APK" \
  "$BUILD_DIR/aligned.apk"

rm -f "$FINAL_APK.idsig"
"$BUILD_TOOLS/apksigner" verify --verbose "$FINAL_APK"
ls -lh "$FINAL_APK"
