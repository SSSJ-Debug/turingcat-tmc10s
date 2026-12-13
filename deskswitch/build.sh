#!/bin/bash
# build.sh —— 编译「桌面切换」APK（Android 4.4 / API19 / armv7，纯 Java，无 .so）
set -e
export JAVA_HOME=~/re-tools/jdk-21.0.12.1+1/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"

SDK=~/re-tools/android-sdk
BT=$SDK/build-tools/34.0.0
PLATFORM=~/re-tools/android-19.jar

P="$(cd "$(dirname "$0")" && pwd)"
B=$P/build
PKG=com.tlm.desk

rm -rf "$B"; mkdir -p "$B/gen" "$B/classes" "$B/dex"

echo "==> [1/5] aapt 打包资源"
"$BT/aapt" package -f -m \
    -J "$B/gen" \
    -M "$P/AndroidManifest.xml" \
    -S "$P/res" \
    -I "$PLATFORM" \
    -F "$B/res.apk"

echo "==> [2/5] javac 编译"
find "$P/src" "$B/gen" -name "*.java" > "$B/sources.txt"
if ! javac -nowarn -source 8 -target 8 \
    -bootclasspath "$PLATFORM" \
    -classpath "$PLATFORM" \
    -d "$B/classes" \
    @"$B/sources.txt" > "$B/javac.log" 2>&1 ; then
    grep -vE "^注:" "$B/javac.log" | head -40
    echo "!!! javac 编译失败"
    exit 1
fi
grep -vE "^注:|bootstrap class path" "$B/javac.log" | head -10 || true

if [ ! -f "$B/classes/com/tlm/desk/DeskService.class" ]; then
    echo "!!! 编译产物缺失"; exit 1
fi

echo "==> [3/5] d8 转 dex"
java -cp ~/re-tools/r8/r8-8.5.35.jar com.android.tools.r8.D8 \
    --min-api 19 --lib "$PLATFORM" --output "$B/dex" \
    $(find "$B/classes" -name "*.class")

echo "==> [4/5] 合入 + zipalign"
cp "$B/res.apk" "$B/unsigned.apk"
cd "$B/dex" && zip -q -X "$B/unsigned.apk" classes.dex
"$BT/zipalign" -f -p 4 "$B/unsigned.apk" "$B/aligned.apk"

echo "==> [5/5] 签名"
KS=$P/switch.jks
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias sw -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass sw123456 -keypass sw123456 \
        -dname "CN=LM,OU=LM,O=LM,L=SZ,ST=GD,C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-key-alias sw \
    --ks-pass pass:sw123456 --key-pass pass:sw123456 \
    --out "$P/deskswitch.apk" "$B/aligned.apk"

echo "==> 完成: $P/deskswitch.apk"
ls -l "$P/deskswitch.apk" | awk '{print $5" bytes"}'
