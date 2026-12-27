#!/usr/bin/env bash
. ci/ui.sh
adb logcat -G 16M; adb logcat -c
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
for round in 1 2; do
echo "=== round $round"
adb shell am instrument -w -r -e class $APP.CastingTest $APP.test/androidx.test.runner.AndroidJUnitRunner | grep -E 'STATUS: test=|STATUS_CODE: -|crashed|^OK|Tests run|Error|Exception' | uniq
adb logcat -d -b all | grep -E 'am_crash|am_kill|am_proc_died|am_anr|am_foreground_service|Killing |has died|ANR in|lowmemorykiller|lmkd|RemoteServiceException|did not then call|Fatal signal|FATAL|OutOfMemory|Bringing down|JavaBinder.*FAILED|out of memory|: CRASH' | grep -iE 'relay|FATAL|lowmem|lmk' | tail -25 | cut -c1-330
adb shell run-as $APP cat files/report.txt | tail -45 | cut -c1-400
adb logcat -c
done
