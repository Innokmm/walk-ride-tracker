#!/usr/bin/env bash
# Smoke test on an emulator: upgrade from the previous release, open every tab, fail on any crash.
set -u
PKG=app.walkride
NEW=$(ls new/*.apk | head -1)
adb wait-for-device

open_tabs() {
  for t in 0 1 2 3 0; do
    adb shell am start -W -S -n $PKG/.MainActivity --ei tab $t >/dev/null
    sleep 6
  done
}

if ls old/*.apk >/dev/null 2>&1; then
  echo "== Installing previous release $(ls old/*.apk)"
  adb install -r old/*.apk
  adb shell pm grant $PKG android.permission.ACTIVITY_RECOGNITION || true
  adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
  adb shell am start -W -n $PKG/.MainActivity >/dev/null
  sleep 8
fi

echo "== Installing new build $NEW"
adb logcat -c   # only crashes from the new build count
adb install -r "$NEW"
adb shell pm grant $PKG android.permission.ACTIVITY_RECOGNITION || true
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
open_tabs

# Night mode pass (app follows system theme by default)
adb shell cmd uimode night yes || true
sleep 2
open_tabs
adb shell cmd uimode night no || true

adb logcat -d -b crash > crash.txt
adb logcat -d | grep -E "AndroidRuntime|$PKG|FATAL" > app-log.txt || true
if grep -q "FATAL EXCEPTION" crash.txt; then
  echo "== CRASH FOUND"
  cat crash.txt
  exit 1
fi
echo "== No crashes"
