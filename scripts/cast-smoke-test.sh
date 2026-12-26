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
echo "App is running"

adb install "$(find test -name '*androidTest*.apk' | head -1)"
adb shell am instrument -w -e class com.nuvio.app.CastButtonTest \
  "$(adb shell pm list instrumentation | grep nuviocast | head -1 | sed -E 's/instrumentation:([^ ]+).*/\1/')" | tee cast-test.txt
grep -q 'OK (1 test)' cast-test.txt
