#!/bin/bash
# build_router.sh —— 编译「路由器模式」App（Android 4.4 / API19 / armv7）
set -e
export JAVA_HOME=~/re-tools/jdk-21.0.12.1+1/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"

SDK=~/re-tools/android-sdk
BT=$SDK/build-tools/34.0.0
PLATFORM=~/re-tools/android-19.jar
R8=~/re-tools/r8/r8-8.5.35.jar

P="$(cd "$(dirname "$0")" && pwd)"
B=$P/build
PKG=com.tlm.router

rm -rf "$B"; mkdir -p "$B/gen" "$B/classes" "$B/dex"

echo "==> [1/5] aapt 打包资源"
"$BT/aapt" package -f -m \
    -J "$B/gen" \
    -M "$P/AndroidManifest.xml" \
    -A "$P/assets" \
    -I "$PLATFORM" \
    -F "$B/res.apk"

echo "==> [2/5] javac"
find "$P/src" "$B/gen" -name "*.java" > "$B/sources.txt"
javac -nowarn -source 8 -target 8 \
    -bootclasspath "$PLATFORM" \
    -classpath "$PLATFORM" \
    -d "$B/classes" \
    @"$B/sources.txt" 2>&1 | grep -v "^注:" | grep -v "bootstrap class path" || true

if [ ! -f "$B/classes/com/tlm/router/MainActivity.class" ]; then
    echo "!!! 编译失败"; exit 1
fi

echo "==> [3/5] d8"
java -cp "$R8" com.android.tools.r8.D8 \
    --min-api 19 --lib "$PLATFORM" --output "$B/dex" \
    $(find "$B/classes" -name "*.class")

echo "==> [4/5] 合包 + 对齐"
cp "$B/res.apk" "$B/unsigned.apk"
cd "$B/dex" && zip -q -X "$B/unsigned.apk" classes.dex
"$BT/zipalign" -f -p 4 "$B/unsigned.apk" "$B/aligned.apk"

echo "==> [5/5] 签名"
KS=$P/router.jks
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias router -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass tlm123456 -keypass tlm123456 \
        -dname "CN=TLM,OU=TLM,O=TLM,L=SZ,ST=GD,C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-key-alias router \
    --ks-pass pass:tlm123456 --key-pass pass:tlm123456 \
    --min-sdk-version 19 \
    --out "$P/router.apk" "$B/aligned.apk"

ls -la "$P/router.apk"
echo "OK -> $P/router.apk"
