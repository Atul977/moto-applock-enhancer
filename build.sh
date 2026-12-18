#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
if [[ ! -d "$SDK" ]]; then
  echo "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi

BT="$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n1)"
JAR="$(find "$SDK/platforms" -mindepth 2 -maxdepth 2 -name android.jar | sort -V | tail -n1)"

if [[ -z "$BT" || -z "$JAR" ]]; then
  echo "Missing build-tools or android.jar inside $SDK" >&2
  exit 1
fi

echo "Using build-tools: $BT"
echo "Using android.jar: $JAR"

OUT="build"
APK_NAME="moto-applock-enhancer.apk"
rm -rf -- "$OUT"
mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex" "$OUT/res"

# 1. Compile Xposed API compile-time stubs (never packaged into APK)
javac --release 17 -cp "$JAR" -d "$OUT/stubs" $(find stubs -name '*.java')

# 2. Compile module classes against android.jar + stubs
javac --release 17 -cp "$JAR:$OUT/stubs" -d "$OUT/classes" $(find src -name '*.java')

# 3. Dex module classes only
"$BT/d8" --release --min-api 33 --lib "$JAR" --classpath "$OUT/stubs" \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# 4. Compile & link resources, manifest, and assets
"$BT/aapt2" compile --dir res -o "$OUT/res/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -A assets \
  -o "$OUT/unsigned.apk" "$OUT/res/res.zip"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)

# 5. Align + sign
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KEYSTORE="${SIGNING_KEYSTORE:-signing.keystore}"
STOREPASS="${SIGNING_STOREPASS:-motoapplock123}"
KEYPASS="${SIGNING_KEYPASS:-motoapplock123}"
ALIAS="${SIGNING_ALIAS:-module}"

if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -keystore "$KEYSTORE" \
    -storepass "$STOREPASS" -keypass "$KEYPASS" \
    -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Moto AppLock Enhancer, O=Atul977" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$STOREPASS" \
  --ks-key-alias "$ALIAS" --out "$APK_NAME" "$OUT/aligned.apk"
"$BT/apksigner" verify "$APK_NAME"
echo "Built: $(pwd)/$APK_NAME"
