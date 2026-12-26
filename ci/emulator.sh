#!/usr/bin/env bash
# Tries the app as a new user would, then runs the on-device tests.
set -uo pipefail
OUT=build/emulator
APP=io.github.dannymarcode.relay
FILES=/sdcard/Android/data/$APP/files
mkdir -p "$OUT"

ci/permissions.sh || exit 1

adb shell mkdir -p /sdcard/Movies
adb push app/src/androidTest/assets/h264_ac3.mkv "/sdcard/Movies/Harbour.Lights.2024.1080p.mkv"
adb push app/src/androidTest/assets/hevc_dts.mkv "/sdcard/Movies/Night Train S01E02.mkv"
adb shell content call --method scan_volume --uri content://media --arg external_primary
sleep 5
adb shell am start -W -n "$APP/.MainActivity"
sleep 8
problems=0

# Takes a photo, lists the words on screen and checks the expected ones are there.
look() {
    local name=$1
    shift
    adb exec-out screencap -p > "$OUT/$name.png"
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb pull /sdcard/ui.xml "$OUT/$name.xml" > /dev/null
    echo "--- screen: $name"
    grep -oE '(text|content-desc)="[^"]+"[^>]*bounds="[^"]+"' "$OUT/$name.xml" |
        sed -E 's/^(text|content-desc)="([^"]*)".*bounds="([^"]*)"/\3 \2/' | sort -u
    for words in "$@"; do
        grep -qF "$words" "$OUT/$name.xml" || { echo "MISSING on $name: $words"; problems=$((problems + 1)); }
    done
}

look home "Relay" "Search videos" "Harbour.Lights.2024.1080p" "Night Train S01E02"
adb shell input tap 540 640
sleep 5
look sheet "Subtitles" "Choose a TV and play"
# With no TV on the emulator's network, this should open Google's device list.
read -r x y < <(grep -oE 'text="Choose a TV and play"[^>]*bounds="[^"]+"' "$OUT/sheet.xml" |
    sed -E 's/.*\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
[ -n "${x:-}" ] && adb shell input tap "$x" "$y"
sleep 4
look devices

adb shell pidof "$APP" > /dev/null || { echo "The app is no longer running"; problems=$((problems + 1)); }

echo "--- on-device tests"
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r "$APP.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/tests.txt"
grep -vE '^$|STATUS(: (class|current|id|numtests|stream)|_CODE)' "$OUT/tests.txt"
adb pull "$FILES" "$OUT/files"

adb logcat -d > "$OUT/logcat.txt"
echo "--- app messages"
grep -E 'FATAL|AndroidRuntime: (FATAL|java|Caused|	at io.github)| [EWI] Relay' "$OUT/logcat.txt" | head -60

echo "--- segments made on the device"
# Android 11 doesn't let adb copy these off, so there may be none.
for file in "$OUT"/files/*.ts; do
    [ -e "$file" ] || continue
    echo "$(basename "$file") $(ffprobe -v error -count_frames -show_entries stream=codec_name,profile,level,width,height,nb_read_frames,channels -of csv=p=0 "$file" | sort -u | tr '\n' ' ')"
done

grep -q 'OK (' "$OUT/tests.txt" && [ "$problems" = 0 ]
