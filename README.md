# Relay

An ad-free Android app that casts the videos on your phone to any Chromecast, in more or less any format.

The phone never plays the video. It runs a small web server, tells the Chromecast to play from it, and acts as the remote.

**[Download the latest APK](https://github.com/dannymar-code/Relay/releases/latest/download/Relay.apk)** (Android 8 or later)

## How a video reaches the TV

Relay picks the lightest way that the TV can handle, and moves to the next one if the TV refuses.

1. **As it is.** Ordinary MP4 (H.264 with stereo AAC) and WebM files.
2. **Repackaged.** H.264 inside MKV, MP4 or TS. The picture is untouched and the sound becomes stereo AAC, so this is quick.
3. **Converted.** Everything else (H.265, AV1, MPEG-2, DivX, 10-bit, interlaced, 1080p60) becomes H.264 at up to 1080p while it plays.

A Chromecast that Relay doesn't recognise is treated like the oldest model, which every other model can match.

That is Automatic, and what it does is pinned down in `core/src/test/resources/automatic.txt`. The stream settings can keep H.265 as it is for TVs that play it, or pick a size and frame rate. If the TV refuses, Relay goes back to Automatic.

If the phone gets busy or hot while converting, Relay eases off to a quicker setting and then 720p, and goes back up later. There is also an experimental setting to convert with the phone's video chip. Its first piece is checked for exact timing and a matching picture before it is used. `native/patches` has the change to FFmpeg that makes its cuts exact.

Text subtitles, inside the video or in a separate file, are sent to the TV. Picture-based ones (Blu-ray, DVD) are drawn onto the video.

## Known limits

- HDR videos are converted without colour mapping, so they look washed out.
- 4K files are scaled to 1080p, which only fast phones can do in real time.

## Layout

- `core/` is the engine: it decides how to send a file, runs FFmpeg and serves the result. Plain Kotlin, tested on a desktop.
- `app/` is the Android app and Google Cast connection.
- `native/` builds FFmpeg and a small file inspector from official sources.
- `.github/workflows/build.yml` builds the APK and tests it on an emulator.

## Licences

The APK contains FFmpeg and x264, built under the GNU GPL version 2 or later, and dav1d (BSD 2-Clause). They run as separate programs. `native/build.sh` is the exact recipe used to build them.
