#!/usr/bin/env bash
# BigPng APK build script.
# Needs: JDK 17 (javac/java/keytool), Android SDK with platform android-23
# (or newer) and build-tools (aapt2/zipalign/apksigner). D8 comes from
# build-tools/d8 when present, otherwise tools/r8.jar is downloaded once.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

# ------------------------------------------------------------------ Java
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAVA="$JAVA_HOME/bin/java"
  KEYTOOL="$JAVA_HOME/bin/keytool"
else
  JAVAC="$(command -v javac || true)"
  JAVA="$(command -v java || true)"
  KEYTOOL="$(command -v keytool || true)"
fi
[ -n "$JAVAC" ] && [ -n "$JAVA" ] && [ -n "$KEYTOOL" ] || {
  echo "需要 JDK（javac/java/keytool），请安装 JDK 17 或设置 JAVA_HOME" >&2
  exit 1
}

# ------------------------------------------------------------- Android SDK
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}"
if [ ! -d "$SDK" ]; then
  echo "未找到 Android SDK（请设置 ANDROID_HOME）" >&2
  exit 1
fi

# Prefer android-23 to match minSdk; fall back to the newest installed platform.
AJ=""
if [ -f "$SDK/platforms/android-23/android.jar" ]; then
  AJ="$SDK/platforms/android-23/android.jar"
else
  AJ="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
[ -n "$AJ" ] || {
  echo "未找到 android.jar，请安装 platform android-23 或更新版本" >&2
  exit 1
}

BT=""
while IFS= read -r d; do
  if [ -x "$d/aapt2" ] && [ -x "$d/zipalign" ] && [ -x "$d/apksigner" ]; then
    BT="$d"
    break
  fi
done < <(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V -r)
[ -n "$BT" ] || {
  echo "未找到 build-tools（需要 aapt2/zipalign/apksigner）" >&2
  exit 1
}
AAPT2="$BT/aapt2"

# ------------------------------------------------------------------- D8
D8_MODE=""
D8_BIN=""
if [ -x "$BT/d8" ]; then
  D8_BIN="$BT/d8"
  D8_MODE="bin"
elif [ -f "$ROOT/tools/r8.jar" ]; then
  D8_MODE="jar"
else
  echo "未找到 d8，尝试下载 R8/D8 到 tools/r8.jar ..."
  mkdir -p "$ROOT/tools"
  for u in \
    "https://maven.aliyun.com/repository/google/com/android/tools/r8/8.2.42/r8-8.2.42.jar" \
    "https://repo1.maven.org/maven2/com/android/tools/r8/8.2.42/r8-8.2.42.jar" \
    "https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.2.42/r8-8.2.42.jar"; do
    if command -v curl >/dev/null 2>&1 && curl -fsSL --retry 2 -o "$ROOT/tools/r8.jar.part" "$u"; then
      mv "$ROOT/tools/r8.jar.part" "$ROOT/tools/r8.jar"
      break
    fi
    if command -v wget >/dev/null 2>&1 && wget -q -O "$ROOT/tools/r8.jar.part" "$u"; then
      mv "$ROOT/tools/r8.jar.part" "$ROOT/tools/r8.jar"
      break
    fi
  done
  [ -f "$ROOT/tools/r8.jar" ] || {
    echo "下载 r8.jar 失败，请手动放置 tools/r8.jar" >&2
    exit 1
  }
  D8_MODE="jar"
fi

VERSION_CODE="${VERSION_CODE:-21}"
VERSION_NAME="${VERSION_NAME:-3.0}"

rm -rf build out
mkdir -p build/res build/gen build/classes build/dex out

"$AAPT2" compile --dir res -o build/res/compiled.zip
"$AAPT2" link \
  -o build/base.apk \
  -I "$AJ" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 23 \
  --target-sdk-version 28 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  build/res/compiled.zip

"$JAVAC" --release 8 -Xlint:-options -classpath "$AJ" \
  -d build/classes $(find src build/gen -name '*.java')

if [ "$D8_MODE" = "bin" ]; then
  "$D8_BIN" --release --lib "$AJ" --min-api 23 --output build/dex \
    $(find build/classes -name '*.class')
else
  "$JAVA" -cp "$ROOT/tools/r8.jar" com.android.tools.r8.D8 \
    --release --lib "$AJ" --min-api 23 --output build/dex \
    $(find build/classes -name '*.class')
fi

python3 - <<'PY'
import zipfile
with zipfile.ZipFile('build/base.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('build/dex/classes.dex', 'classes.dex')
PY

"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

# ---------------------------------------------------------------- signing
KS="${KEYSTORE:-keystore/debug.jks}"
KS_PASS="${KEYSTORE_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-dsh}"
KEY_PASS="${KEY_PASS:-android}"
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  "$KEYTOOL" -genkeypair -keystore "$KS" \
    -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=BigPng"
fi

"$BT/apksigner" sign \
  --ks "$KS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out out/BigPng.apk \
  build/aligned.apk

cp out/BigPng.apk "out/BigPng-${VERSION_NAME}.apk"
"$BT/apksigner" verify --verbose out/BigPng.apk
"$AAPT2" dump badging out/BigPng.apk | head -6
ls -la out/
