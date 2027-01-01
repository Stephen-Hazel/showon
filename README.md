# showon

Show your phone's screen on a tablet over Wi-Fi. One app, two modes:

- **Tablet:** open showon and tap **Show a phone's screen on this device**.
- **Phone:** open showon, tap the tablet's name (or type the address shown
on the tablet), then allow the screen-capture prompt.

Both devices must be on the same Wi-Fi network. Video only, no sound.

## Install

Download `showon.apk` from the [latest release](../../releases/tag/latest)
on **both** devices and open it.

https://github.com/Stephen-Hazel/showon/releases/tag/latest

Android will ask you to allow installs from your browser or file manager the first time.

## How it works

The phone captures its screen with `MediaProjection`, encodes it as H.264 with `MediaCodec`
(up to 1920 px on the long side, 8 Mbit/s, 30 fps) and streams it over TCP port 47800.
The tablet advertises itself with network service discovery, decodes with `MediaCodec`
in low-latency mode and draws the video full screen. Rotating the phone restarts the
encoder at the new size.

## Build

GitHub Actions builds the APK on every push to `main`. Locally: `gradle assembleDebug`
with the Android SDK installed (compileSdk 35, Gradle 8.14, JDK 17+).
