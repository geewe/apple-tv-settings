#!/bin/bash
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="$HOME/Library/Android/sdk"
BT="$SDK/build-tools/37.0.0"
AJ="$SDK/platforms/android-36/android.jar"
LIBS="$ROOT/libs"
CP="$AJ:$(ls "$LIBS"/*.jar | tr '\n' ':')"
OUT="$ROOT/build"
cd "$ROOT"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/toolcls" "$OUT/tooldex" "$OUT/dex" "$OUT/res" "$ROOT/assets" "$ROOT/res/mipmap-xxxhdpi"

# 1. build ConnectTool helper dex (assets/connect.dex)
javac -source 8 -target 8 -encoding UTF-8 -cp "$AJ" -d "$OUT/toolcls" src/com/tvbox/appletvsettings/tool/ConnectTool.java 2>&1 | grep -v '警告\|warning' || true
"$BT/d8" --lib "$AJ" --min-api 28 --output "$OUT/tooldex" $(find "$OUT/toolcls" -name '*.class') 2>&1 | grep -v 'Warning' || true
cp "$OUT/tooldex/classes.dex" "$ROOT/assets/connect.dex"

# 2. aapt2 compile + link
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$AJ" --manifest AndroidManifest.xml -A assets --java "$OUT/gen" "$OUT/res.zip"

# 3. compile java
find src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt" 2>&1 | grep -v '警告\|warning\|注:' || true

# 4. d8 main classes (+ bundled libs: Media3 ExoPlayer, guava, androidx) to classes.dex
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --lib "$AJ" --min-api 28 --output "$OUT/dex" @"$OUT/classes.txt" "$LIBS"/*.jar 2>&1 | grep -v 'Warning' || true

# 5. add classes.dex into apk (zip)
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unaligned.apk" <<'PY'
import sys, zipfile
src, dex, dst = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(src, 'r') as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, 'classes.dex')
PY

# 6. zipalign + sign
"$BT/zipalign" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
KS="$ROOT/keystore.jks"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias app -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TVBox Settings, OU=Dev, O=TVBox, L=CN, S=CN, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-key-alias app --ks-pass pass:android --key-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --out "$OUT/settings.apk" "$OUT/aligned.apk"
"$BT/zipalign" -f -p 4 "$OUT/settings.apk" "$OUT/settings-final.apk" 2>/dev/null || cp "$OUT/settings.apk" "$OUT/settings-final.apk"
echo "BUILT: $OUT/settings.apk"
ls -lh "$OUT/settings.apk"
