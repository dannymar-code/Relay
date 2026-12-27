#!/usr/bin/env bash
. ci/ui.sh
adb install -r app/build/outputs/apk/debug/app-debug.apk > /dev/null
LIB=$(adb shell pm path $APP | sed 's/package://; s#/base.apk##' | tr -d '\r')/lib/x86_64
adb push app/src/androidTest/assets/hevc_dts.mkv /data/local/tmp/in.mkv > /dev/null
adb shell "run-as $APP sh -c 'cat > cache/in.mkv' < /data/local/tmp/in.mkv"
go() { echo "=== $*"; adb shell "run-as $APP sh -c 'cd cache && rm -f *.ts; timeout 60 $LIB/libffmpeg.so -hide_banner -nostdin -y -copyts -start_at_zero -i in.mkv -map 0:0 -map 0:1 -vf fps=24,scale=1920:1080,setsar=1,format=nv12 -c:v h264_mediacodec -b:v 8000k -bitrate_mode vbr -g 600 -bf 0 $* -force_key_frames 3.98,7.98 -c:a aac -ac 2 -f segment -segment_format mpegts -individual_header_trailer 0 -segment_times 3.9,7.9 %d.ts; echo exit \$?; ls -l *.ts'" 2>&1 | grep -vE '^(Input|Output|  Meta|  Dura|  Stream|    )' | tail -${N:-45} | cut -c1-260; }
N=16 go -loglevel verbose -profile:v high -level 4.1 -restart_on_forced 1
adb logcat -d | grep -iE 'codec|CCodec|avc' | grep -vE 'MediaProvider|chatty' | tail -5 | cut -c1-220

for n in 0 1 2; do
    adb exec-out run-as $APP cat cache/$n.ts > /tmp/$n.ts
    ffprobe -v error -show_entries packet=codec_type,pts_time,flags -of csv=p=0 /tmp/$n.ts | awk -F, -v n=$n '$1=="video"{c++; if($3~/K/)k=k" "$2; if(!f)f=$2; l=$2} END{print "segment",n,"video frames",c,"from",f,"to",l,"keyframes",k}'
    ffprobe -v error -show_entries stream=codec_name,profile,level,width,height -of csv=p=0 /tmp/$n.ts | sort -u | tr '\n' ' '; echo
done
ffmpeg -loglevel info -i "concat:/tmp/0.ts|/tmp/1.ts|/tmp/2.ts" -i app/src/androidTest/assets/hevc_dts.mkv -filter_complex "[0:v]setpts=N/24/TB[a];[1:v]setpts=N/24/TB,format=yuv420p[b];[a][b]ssim" -an -f null - 2>&1 | grep -oE 'SSIM.*|frame= *[0-9]+' | tail -2
