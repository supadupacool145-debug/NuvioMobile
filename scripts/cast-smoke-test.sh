#!/usr/bin/env bash
# Installs the test build on an emulator and fails if it crashes in its first minute.
set -eu
APK=$(find . -name 'nuvio-cast*' -type f | head -1)
adb install "$APK"
adb logcat -c
adb shell monkey -p com.nuviodebug.com -c android.intent.category.LAUNCHER 1
sleep 60
adb exec-out screencap -p > launch.png
adb logcat -d | grep -E 'NuvioCast|CastContext|FATAL EXCEPTION|AndroidRuntime' | tail -40 || true
adb shell pidof com.nuviodebug.com
! adb logcat -d -b crash | grep -q com.nuviodebug.com
echo "App is running"

adb install "$(find test -name '*.apk' | head -1)"
adb shell am instrument -w -e class com.nuvio.app.CastButtonTest \
  "$(adb shell pm list instrumentation | grep nuviodebug | head -1 | sed -E 's/instrumentation:([^ ]+).*/\1/')" | tee cast-test.txt
grep -q 'OK (1 test)' cast-test.txt
