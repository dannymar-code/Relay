#!/usr/bin/env bash
# Opens a freshly installed app and answers every permission question with "Allow",
# by tapping the real buttons, to prove the questions go away.
set -uo pipefail
APP=io.github.dannymarcode.relay
OUT=build/emulator
mkdir -p "$OUT"

adb uninstall "$APP" > /dev/null 2>&1
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n "$APP/.MainActivity" > /dev/null
sleep 8

# Nothing should be asked until the person taps "Allow access".
tap_allow_access() {
    read -r a b c d < <(tr '>' '\n' < "$1" | grep 'text="Allow access"' |
        sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/')
    [ -n "${a:-}" ] || { echo "The Allow access button is missing"; exit 1; }
    adb shell input tap $(((a + c) / 2)) $(((b + d) / 2))
    sleep 3
}
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb pull /sdcard/ui.xml "$OUT/permission0.xml" > /dev/null 2>&1
tap_allow_access "$OUT/permission0.xml"

for step in 1 2 3 4 5 6; do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb pull /sdcard/ui.xml "$OUT/permission$step.xml" > /dev/null 2>&1
    echo "--- permission step $step"
    tr '>' '\n' < "$OUT/permission$step.xml" | grep -oE 'text="[^"]+"' | tr '\n' ' '
    echo
    button=$(tr '>' '\n' < "$OUT/permission$step.xml" |
        grep -E 'permission_allow_all_button|permission_allow_button' | head -1 |
        sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/')
    if [ -z "$button" ]; then
        break
    fi
    read -r a b c d <<< "$button"
    adb shell input tap $(((a + c) / 2)) $(((b + d) / 2))
    sleep 3
done

adb shell dumpsys package "$APP" | grep -E 'READ_MEDIA|READ_EXTERNAL|POST_NOTIF' | grep granted
if [ -n "$button" ]; then
    echo "The permission question never went away"
    exit 1
fi
