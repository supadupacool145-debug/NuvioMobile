#!/usr/bin/env bash
# Installs the test build on an emulator and fails if it crashes in its first minute.
set -eu
APK=$(find test -name 'nuvio-cast-emulator.apk' | head -1)
adb install "$APK"
adb logcat -c
adb shell monkey -p com.nuviocast.app -c android.intent.category.LAUNCHER 1
sleep 60
adb exec-out screencap -p > launch.png
adb logcat -d | grep -E 'NuvioCast|CastContext|FATAL EXCEPTION|AndroidRuntime' | tail -40 || true
adb shell pidof com.nuviocast.app
! adb logcat -d -b crash | grep -q com.nuviocast.app
adb shell uiautomator dump /sdcard/ui.xml > /dev/null && adb shell cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | head -20 || true
echo "App is running"

adb install "$(find test -name '*androidTest*.apk' | head -1)"
RUNNER=$(adb shell pm list instrumentation | grep nuviocast | head -1 | sed -E 's/instrumentation:([^ ]+).*/\1/')
for TEST in CastButtonTest CastConversionTest; do
  adb shell am instrument -w -e class "com.nuvio.app.$TEST" "$RUNNER" | tee cast-test.txt
  adb logcat -d | grep -E 'NuvioCast' | tail -40 || true
  grep -q 'OK (1 test)' cast-test.txt
done
adb pull /sdcard/Android/data/com.nuviocast.app/files/cast converted
bash scripts/cast-check-sound.sh converted testFixtures/cast
