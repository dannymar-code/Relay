#!/usr/bin/env bash
# Runs the on-device tests, then opens the app and photographs it.
set -uo pipefail
OUT=build/emulator
APP=io.github.dannymarcode.relay
FILES=/sdcard/Android/data/$APP/files
mkdir -p "$OUT"

adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb shell am instrument -w "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tee "$OUT/tests.txt"
adb pull "$FILES" "$OUT/files"

for permission in READ_MEDIA_VIDEO READ_MEDIA_VISUAL_USER_SELECTED POST_NOTIFICATIONS; do
    adb shell pm grant "$APP" "android.permission.$permission"
done
adb shell mkdir -p /sdcard/Movies
adb push app/src/androidTest/assets/h264_ac3.mkv "/sdcard/Movies/Harbour.Lights.2024.1080p.mkv"
adb push app/src/androidTest/assets/hevc_dts.mkv "/sdcard/Movies/Night Train S01E02.mkv"
adb shell content call --method scan_volume --uri content://media --arg external_primary
sleep 5
adb shell am start -W -n "$APP/.MainActivity"
sleep 8
adb exec-out screencap -p > "$OUT/home.png"
adb shell input tap 540 640
sleep 5
adb exec-out screencap -p > "$OUT/sheet.png"
adb shell uiautomator dump /sdcard/ui.xml && adb pull /sdcard/ui.xml "$OUT/ui.xml"
adb logcat -d > "$OUT/logcat.txt"

grep -q '^OK' "$OUT/tests.txt"
