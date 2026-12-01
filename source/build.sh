#!/usr/bin/env bash
# LSP Kit —— 不依赖 Gradle 的构建脚本
# 依赖：tools/jdk-17、tools/sdk/build-tools/35.0.1、tools/sdk/platforms/android-34、tools/libs/libxposed-api-102.jar
set -euo pipefail

# 关闭 MSYS 路径自动转换，统一用 Windows 风格路径
export MSYS2_ARG_CONV_EXCL='*'
export MSYS_NO_PATHCONV=1

PROJ="C:/Users/Z/WorkBuddy/2026-11-30-22-29-42"
TOOLS="$PROJ/tools"
JH="$TOOLS/jdk-17.0.21.1+2"
BT="$TOOLS/sdk/build-tools/35.0.1"
ANDROID_JAR="$TOOLS/sdk/platforms/android-34/android.jar"
API_JAR="$TOOLS/libs/libxposed-api-102.jar"
KS="$TOOLS/keystore/lsp.jks"

MOD="$PROJ/module"
OUT="$MOD/build"
# 版本号唯一来源：module/AndroidManifest.xml（勿在此处另写一份）
VER_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MOD/AndroidManifest.xml" | head -1)"
APK_NAME="TG-Module-${VER_NAME}-$(date +%Y%m%d-%H%M)"

JAVA="$JH/bin/java.exe"
JAVAC="$JH/bin/javac.exe"
KEYTOOL="$JH/bin/keytool.exe"

if [ "${1:-}" = "clean" ]; then rm -rf "$OUT"; echo "cleaned"; exit 0; fi

echo "== 0. 准备 =="
# 注：module/build 受环境 safe-delete 保护，rm -rf 会触发坏掉的 genie-trash 钩子。
# 改成只确保子目录存在（后续步骤都是覆盖写入，旧 apk 残留不影响新构建）。
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

if [ ! -f "$KS" ]; then
  echo "-- 生成本地签名证书"
  mkdir -p "$(dirname "$KS")"
  "$KEYTOOL" -genkeypair -keystore "$KS" -alias lsp -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=LSP Kit, O=Dev, C=CN" >/dev/null 2>&1
fi

echo "== 1. 编译资源 (aapt2) =="
"$BT/aapt2.exe" compile --dir "$MOD/res" -o "$OUT/res.zip"

echo "== 2. 链接资源与清单 (aapt2 link) =="
"$BT/aapt2.exe" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$MOD/AndroidManifest.xml" \
  "$OUT/res.zip" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34

echo "== 3. 编译 Java =="
find "$MOD/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVAC" -source 11 -target 11 -nowarn -encoding UTF-8 \
  -cp "$ANDROID_JAR;$API_JAR" \
  -d "$OUT/classes" \
  "@$OUT/sources.txt"

echo "== 4. dex (d8) =="
"$JH/bin/jar.exe" cf "$OUT/classes.jar" -C "$OUT/classes" .
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 26 \
  --lib "$ANDROID_JAR" \
  --output "$OUT/dex" \
  "$OUT/classes.jar"

echo "== 5. 打包 dex 与 META-INF/xposed =="
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$MOD/resources" <<'PY'
import os, sys, zipfile
apk, dex, resdir = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
    for root, _, files in os.walk(resdir):
        for f in files:
            p = os.path.join(root, f)
            arc = os.path.relpath(p, resdir).replace('\\', '/')
            z.write(p, arc)
            print('  +', arc)
PY

echo "== 6. 对齐 (zipalign) =="
"$BT/zipalign.exe" -p -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "== 7. 签名 (apksigner) =="
"$JAVA" -jar "$BT/lib/apksigner.jar" sign \
  --ks "$KS" --ks-key-alias lsp \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/$APK_NAME.apk" "$OUT/aligned.apk"

"$JAVA" -jar "$BT/lib/apksigner.jar" verify --print-certs "$OUT/$APK_NAME.apk" | head -6

echo
echo "== 完成 =="
ls -lh "$OUT/$APK_NAME.apk"
echo "APK=$OUT/$APK_NAME.apk"
