#!/usr/bin/env bash
. ci/ui.sh
adb root; sleep 3; adb wait-for-device; adb logcat -c
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
for name in changingYourMindQuicklyIsHarmless appliesChosenSettingsWhilePlaying; do
echo "=== $name"
adb shell am instrument -w -r -e class $APP.CastingTest#$name $APP.test/androidx.test.runner.AndroidJUnitRunner > /tmp/i.txt &
for i in $(seq 1 60); do
    n=$(adb shell pgrep -f libffmpeg.so | wc -l)
    [ "$n" != "$last" ] && echo "$(date +%T.%N | cut -c1-12) converters running: $n"
    last=$n
    if [ "$n" -ge 3 ] && [ -z "$dumped" ]; then
        dumped=1; sleep 0.5
        echo "--- converters"; adb shell ps -ef | grep libffmpeg | cut -c1-120
        echo "--- threads"; timeout 20 adb shell debuggerd -j $(adb shell pidof $APP) > /tmp/dump.txt 2>&1
        python3 - <<'P'
import re
t=open('/tmp/dump.txt').read()
for b in re.split(r'\n\n',t):
    if re.search(r'dannymarcode|ffmpeg|UNIXProcess',b) : print('\n'.join(x[:170] for x in b.strip().split('\n') if not x.strip().startswith('|'))[:1800]); print()
P
    fi
    kill -0 $! 2>/dev/null || break
    sleep 0.4
done
wait; grep -E '^OK|Tests run|crashed|Error|Exception' /tmp/i.txt | head -5; dumped=
done
