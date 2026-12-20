#!/bin/zsh
# Builds and installs the probe without Gradle (SDK tools only). Usage: ./build.sh [device-serial]
set -e
cd "${0:A:h}"
SDK=${ANDROID_HOME:-~/Library/Android/sdk}; B=$SDK/build-tools/36.1.0; JAR=$SDK/platforms/android-35/android.jar
rm -rf build && mkdir -p build/gen build/cls build/dex
$B/aapt2 compile --dir res -o build/res.zip
$B/aapt2 link -I $JAR --manifest AndroidManifest.xml --min-sdk-version 33 --target-sdk-version 35 --java build/gen -o build/base.apk build/res.zip
javac -nowarn --release 17 -cp $JAR -d build/cls src/dev/probe/Svc.java build/gen/dev/probe/R.java
$B/d8 --lib $JAR --min-api 33 --output build/dex build/cls/dev/probe/*.class
(cd build/dex && zip -q ../base.apk classes.dex)
$B/zipalign -f 4 build/base.apk build/aligned.apk
$B/apksigner sign --ks ~/.android/debug.keystore --ks-pass pass:android --out build/probe.apk build/aligned.apk 2>/dev/null
[ -n "$1" ] && adb -s "$1" install -r build/probe.apk
echo built build/probe.apk
