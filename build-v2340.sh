#!/bin/bash
set -e
# Same no-Gradle build system as Class Routine / Medicine Manager:
# OpenJDK 17 + Android SDK platform 34 / build-tools 34.0.0.
if [ -x /usr/lib/jvm/java-17-openjdk-amd64/bin/javac ]; then
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
else
  export JAVA_HOME=$HOME/jdk17/usr/lib/jvm/java-17-openjdk-amd64
fi
export PATH=$JAVA_HOME/bin:$PATH
WORK=~/workspace/Bus-Tracker-Android
SDK=~/android-sdk
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
SRC=$WORK/app-src/app/src/main
BUILD=$WORK/build-v2340
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex"
echo "== aapt2 compile =="
"$BT/aapt2" compile --dir "$SRC/res" -o "$BUILD/compiled.zip"
echo "== aapt2 link =="
"$BT/aapt2" link -o "$BUILD/app-unsigned.apk" -I "$AJAR" \
  --manifest "$SRC/AndroidManifest.xml" -R "$BUILD/compiled.zip" \
  -A "$SRC/assets" --auto-add-overlay
echo "== javac =="
javac -encoding UTF-8 -cp "$AJAR" -d "$BUILD/classes" \
  "$SRC/java/com/bustracker/app/"*.java
echo "== d8 =="
"$BT/d8" --lib "$AJAR" --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name '*.class')
echo "== add dex =="
python3 - "$BUILD/app-unsigned.apk" "$BUILD/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print("dex added")
PY
echo "== zipalign =="
"$BT/zipalign" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"
echo "== apksigner =="
"$BT/apksigner" sign --ks "$WORK/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$WORK/Bus-Tracker-v2.3.40.apk" \
  "$BUILD/app-aligned.apk"
cp "$WORK/Bus-Tracker-v2.3.40.apk" "$WORK/Bus-Tracker.apk"
echo "== verify =="
"$BT/apksigner" verify "$WORK/Bus-Tracker-v2.3.40.apk" && echo "apksigner OK"
ls -lh "$WORK/Bus-Tracker-v2.3.40.apk"
sha256sum "$WORK/Bus-Tracker-v2.3.40.apk"
