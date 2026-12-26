#!/usr/bin/env bash
# Makes the short videos the emulator tests play.
set -euo pipefail
OUT=app/src/androidTest/assets
mkdir -p "$OUT"
make() {
    local name=$1 size=$2 seconds=$3
    shift 3
    ffmpeg -y -loglevel error -f lavfi -i "testsrc2=s=$size:r=24:d=$seconds" \
        -f lavfi -i "sine=frequency=440:duration=$seconds" "$@" "$OUT/$name"
}
make h264_ac3.mkv 1920x1080 20 -c:v libx264 -preset veryfast -g 72 -c:a ac3 -ac 6
make hevc_dts.mkv 1920x1080 12 -c:v libx265 -preset ultrafast -x265-params log-level=none -pix_fmt yuv420p10le -c:a dca -strict -2 -ac 6
make av1_opus.mkv 1280x720 12 -c:v libsvtav1 -preset 12 -c:a libopus
