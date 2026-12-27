#!/usr/bin/env bash
. ci/ui.sh
adb install -r app/build/outputs/apk/debug/app-debug.apk > /dev/null
LIB=$(adb shell pm path $APP | sed 's/package://; s#/base.apk##' | tr -d '\r')/lib/x86_64
adb push app/src/androidTest/assets/hevc_dts.mkv /data/local/tmp/in.mkv > /dev/null
adb shell "run-as $APP sh -c 'cat > cache/in.mkv' < /data/local/tmp/in.mkv"
go() { echo "=== $*"; adb shell "run-as $APP sh -c 'cd cache && rm -f *.ts; timeout 60 $LIB/libffmpeg.so -hide_banner -nostdin -y -copyts -start_at_zero -i in.mkv -map 0:0 -map 0:1 -vf fps=24,scale=1920:1080,setsar=1,format=nv12 -c:v h264_mediacodec -b:v 8000k -bitrate_mode vbr -g 600 -bf 0 $* -force_key_frames 3.98,7.98 -c:a aac -ac 2 -f segment -segment_format mpegts -individual_header_trailer 0 -segment_times 3.9,7.9 %d.ts; echo exit \$?; ls -l *.ts'" 2>&1 | grep -vE '^(Input|Output|  Meta|  Dura|  Stream|    )' | tail -${N:-45} | cut -c1-260; }
N=70 go -loglevel debug -profile:v high -level 4.1 -restart_on_forced 1
go -loglevel verbose -restart_on_forced 1
go -loglevel verbose
adb logcat -d | grep -iE 'codec|CCodec|avc' | grep -vE 'MediaProvider|chatty' | tail -30 | cut -c1-220
