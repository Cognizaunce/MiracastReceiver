# Miracast Receiver for Android TV

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Android](https://img.shields.io/badge/Android-5.0%2B-green.svg)](https://developer.android.com)

An Android TV app that receives casts from phones, tablets and computers over Miracast, DLNA and AirPlay.

This is a fork of [weekdayjast/MiracastReceiver](https://github.com/weekdayjast/MiracastReceiver) focused on Miracast (WFD) and DLNA for 32-bit Android devices. Differences from upstream:

- Package name `com.cognizaunce.miracastreceiver`, so it installs as a separate app
- Huawei Cast+ and its closed-source libraries are removed
- Miracast input forwarding (UIBC) is removed: keys, mouse and touch are never sent to the PC
- English code comments and documentation; the Chinese translations are removed

---

### ✨ Features

- **🍎 AirPlay Support**: Perfect compatibility with iPhone, iPad, and Mac
  - Screen mirroring (FairPlay decryption + H.264 hardware decoding)
  - Video casting
  - Audio streaming
  - The TV remote's volume and playback keys control the sender, if it supports that

- **📺 DLNA/UPnP Support**: Compatible with DLNA clients across platforms
  - Bilibili, Youku, iQiyi video apps
  - Windows Media Player
  - VLC Player
  - Emby, Plex media servers

- **Experimental Google Cast media receiver**: HTTP/HTTPS audio/video through ExoPlayer with playback controls and status feedback. Implements the Default Media Receiver; Google device-certificate validation, YouTube-specific protocols and screen mirroring are unsupported. See [scope and testing](MiracastReceiver/GOOGLE-CAST.md).

- **🖥️ Miracast/WFD**: The protocol behind both Windows Wireless Display and Android's built-in screen casting (**root required on some TVs**, see [Known Issues](#-known-issues))
  - Full RTSP session negotiation (M1–M7)
  - MPEG-2 TS demuxing + H.264 hardware decoding, fed straight to MediaCodec
  - AAC / LPCM audio decoding, played as it arrives alongside the video
  - Wi-Fi Direct P2P with WFD IE injection (discoverable via `Win+K` and Android screen casting)
  - ~60–130 ms end-to-end latency, usable as a wireless second display
  - See [Root Setup Guide](ROOT-SETUP.md)

- **🎬 Powerful Playback**
  - HTTP/HTTPS video streams
  - HLS (.m3u8) live streams
  - Multiple video formats (MP4, MKV, AVI, etc.)
  - Image slideshow
  - Playback speed control (0.5x - 2x)
  - Quality selection (480p - 1080p)

- **⚡ Auto-start on boot**: The receiver service starts in the background after the TV boots, no need to open the app
  - Miracast starts immediately over Wi-Fi Direct without a router connection; AirPlay/DLNA and other LAN services wait for an IP to avoid advertising the wrong address
  - Can be turned off with the "Start receiver on boot" switch in the settings menu

### 📱 Supported Sources

| Platform | Protocol | Status | Notes |
|----------|----------|--------|-------|
| iPhone/iPad | AirPlay | ✅ Perfect | Screen mirroring, video, audio casting |
| Android | DLNA | ✅ Perfect | Bilibili, Youku apps |
| Android | Miracast | ✅ Supported (root on some TVs) | Found by the built-in screen cast, full mirroring with audio |
| Windows | DLNA | ✅ Perfect | Media player casting |
| Windows | Miracast | ✅ Supported (root on some TVs) | Discoverable via `Win+K`, works as second display, with audio |
| Mac | AirPlay | ✅ Perfect | Native system support |
| Emby/Plex | DLNA | ✅ Compatible | Media server casting |

### 🚀 Quick Start

#### Download & Install

1. Build the APK from source (see [Build from Source](#️-build-from-source)); this fork has no prebuilt releases
   - **ARM64**: For most modern Android TVs
   - **ARM32**: For devices running a 32-bit ARM system; choose the APK matching the system architecture

   > **Android 5.0/5.1 compatibility remains incomplete**: The default build declares API 21 as its minimum, but installation and runtime issues remain, so support is not guaranteed. See [Issue #54](https://github.com/weekdayjast/MiracastReceiver/issues/54). The UxPlay variant requires Android 6.0 (API 23) and cannot be installed on Android 5. Choosing ARM32 does not resolve OS-version or signing compatibility issues.

2. Install on Android TV:
   - USB: Copy APK to USB drive, plug into TV, install via file manager
   - ADB: `adb install app-armeabi-v7a-debug.apk`
   - Remote ADB: `adb connect <TV_IP>:5555 && adb install app-armeabi-v7a-debug.apk`

#### Usage

1. Launch **Miracast Receiver** on your Android TV
2. The app displays device name, IP address, and connection code
3. Cast from your device:

**iPhone/iPad**:
- Control Center → Screen Mirroring → Select your TV name
- Or tap AirPlay icon in video apps

**Android Phone**:
- Tap cast button in DLNA-enabled apps (e.g., Bilibili)
- Select the displayed device name
- Or use the system's built-in screen cast / wireless display (Miracast, root required on some TVs — see [Known Issues](#-known-issues))

**Windows**:
- Use "Play To" in VLC or Windows Media Player
- Or cast from Emby, Plex media servers
- Or press `Win+K` to connect a wireless display (Miracast, root required on some TVs)

### TV names (Issue #33)

Click the displayed device name on the main screen to edit it directly. The input offers room presets and the system name in its dropdown, and a button opens a QR code for a phone on the same LAN. Open the scanned link in a browser and save; no phone app is required. The QR link expires after ten minutes or when the dialog closes or the app leaves the foreground.

Names persist across restarts and refresh AirPlay, DLNA and Google Cast discovery without restarting playback. Reopen the sender’s device list after saving. Custom names allow up to 48 UTF-8 bytes. Devices enabling WFD through root also synchronize the Wi-Fi Direct / Windows Win+K name, including at service startup. Wi-Fi Direct names are shortened at complete character boundaries to 32 UTF-8 bytes; other devices remain subject to system permissions.

Upstream screenshots (taken with the Chinese UI): select the current name on the [home screen](docs/images/tv-name-home.png), choose a [room preset](docs/images/tv-name-presets.png) or type a custom name, then [save](docs/images/tv-name-edit.png). The same dialog offers QR naming from a phone browser on the same LAN. Non-root system Wi-Fi Direct names may remain unchanged; see Known Issues below.

### 🛠️ Build from Source

#### Requirements

- Android Studio 2026.1+
- Android SDK API 36
- JDK 17+
- Gradle 8.11.1

#### Build Steps

```bash
# Clone repository
git clone https://github.com/Cognizaunce/MiracastReceiver.git
cd MiracastReceiver

# Build debug APK
cd MiracastReceiver
./gradlew assembleDebug

# Build release APK (requires signing configuration)
./gradlew assembleRelease

# Build 64-bit and 32-bit APKs
./gradlew assembleRelease -PbuildArm64=true
./gradlew assembleRelease -PbuildArm32=true
```

Output APKs: `app/build/outputs/apk/`

### 📖 Documentation

- [Development Guide](DEVELOPMENT.md) - Building, installing and debugging
- [Miracast Root Setup](ROOT-SETUP.md) - Enabling steps, protocol implementation notes, troubleshooting
- [Windows Wireless Display](WIRELESS-DISPLAY.md) - Miracast background
- [Collecting Logs](ADB-LOGS.md) - Collecting ADB logs for a bug report

### 🔧 Tech Stack

- **Language**: Kotlin
- **Configured min SDK**: Android 5.0 (API 21) for the default build, with Android 5.x compatibility still incomplete; Android 6.0 (API 23) for the UxPlay variant
- **Target SDK**: Android 14 (API 36)
- **UI Framework**: Android TV Leanback
- **Video Player**: ExoPlayer (Media3)
- **Networking**: OkHttp, mDNS/NSD
- **Protocols**: AirPlay, DLNA/UPnP, Miracast/WFD, RTSP, RTP

### 🙏 Acknowledgements & References

- Thanks to [UxPlay](https://github.com/FDH2/UxPlay) for its AirPlay protocol implementation and [android-airplay-server](https://github.com/jqssun/android-airplay-server) for the Android integration and rendering reference. Their license and source notices are retained.

- AirPlay screen mirroring is inspired by and references the protocol flow and implementation ideas from [PhairPlay](https://github.com/mazer666/PhairPlay).
- Google Cast media reception references [openchromecast](https://github.com/yukarikaname/openchromecast), with its MIT copyright and license retained.

### 🐛 Known Issues

1. **Miracast (Windows Wireless Display / Android Screen Cast) Requires Root on Some TVs**
   - To be found by Windows `Win+K` and Android screen casting, the TV must broadcast the WFD IE
   - **TVs with built-in screen mirroring (e.g. Sony BRAVIA) need no root**: the system already broadcasts the WFD IE
     and the app takes over the session. Check with `adb shell settings get global wifi_display_on` — `1` means this case
   - On other TVs, broadcasting the WFD IE requires the signature-level `CONFIGURE_WIFI_DISPLAY` permission,
     so the app can only inject it after rooting; without root, use DLNA casting instead
   - The "allow connection?" prompt on the TV when connecting is the system's Wi-Fi Direct authorization — just confirm it
   - See [Root Setup Guide](ROOT-SETUP.md)

2. **Emby Casting Compatibility**
   - Some Emby clients may require special SOAP format handling

3. **Incorrect Miracast name with non-root Wi-Fi Direct casting**
   - On non-root devices using system Wi-Fi Direct / screen mirroring, Android casting and Windows `Win+K` may show `Android_xxxx` or the system model instead of the TV name configured in the app
   - This Wi-Fi Direct name is system-managed; renaming in the app or via the QR page cannot guarantee it will be synchronized on non-root devices
   - Since Android 11, renaming it requires system permissions such as `NETWORK_SETTINGS`, so the app
     cannot change it and the system default `Android_xxxx` remains
   - If the TV has a Wi-Fi Direct page under Settings → Network, rename it there; otherwise devices enabling WFD through root synchronize the name through this app
   - AirPlay / DLNA / Google Cast use the app’s TV name, falling back to the TV system device name

4. **"Display over other apps" permission required**
   - Since Android 10, apps may not open screens from the background. When the app is not open
     (after auto-start on boot, or after returning to the home screen), the player is blocked and casting appears to do nothing
   - The app prompts for it on first launch and opens the system settings page; if the TV has no such page, grant it via adb:
     `adb shell appops set com.cognizaunce.miracastreceiver SYSTEM_ALERT_WINDOW allow`

5. **Unresolved: resolution declaration after rotating Android Miracast**
   - Receiver rotation, saved angles and black-bar fitting are supported, but some Android senders still transmit portrait content inside a landscape 1920×1080 frame
   - Custom resolution extensions work only with compatible senders; rotating and reconnecting do not guarantee a stream matching the receiver’s actual dimensions with width and height exchanged
   - Enlarging the content cannot recover detail already lost at the sender, so rotated mirroring can remain blurry. See [rotation details](MiracastReceiver/MIRACAST-ROTATION.md)

### 🗺️ Roadmap

- **Enhance AirPlay Support**
  - Optimize screen mirroring stability and latency
  - Improve audio-video synchronization

- **Complete Miracast Casting (Windows / Android)** (audio and video work — see [Root Setup Guide](ROOT-SETUP.md))
  - Push latency down further (currently ~60–130 ms)
  - Support `wfd_idr_request_capability` to request a keyframe after packet loss
  - Explore on-demand group creation instead of holding the Wi-Fi Direct interface permanently

### 🤝 Contributing

Issues and Pull Requests are welcome!

### 📄 License

This project is licensed under the MIT License - see [LICENSE](LICENSE) file for details

---

## 📞 Contact

- Upstream issues: [https://github.com/weekdayjast/MiracastReceiver/issues](https://github.com/weekdayjast/MiracastReceiver/issues)

## ⭐ Star History

If you find this project helpful, please give it a star!

## 🙏 Upstream contributors

Thanks to the following contributors for their code, improvements, and device testing, and to everyone who reports issues, shares logs, and helps test the app.

| Contributor |
| --- |
| [@arjuntam](https://github.com/arjuntam) |
| [@Googler0825](https://github.com/Googler0825) |
| [@aby1987](https://github.com/aby1987) |
| [@dcstf](https://github.com/dcstf) |
| [@ShaoxiongXu](https://github.com/ShaoxiongXu) |
| [@jiangyanfeng](https://github.com/jiangyanfeng) |
| [@batdautunay](https://github.com/batdautunay) |
| [@FF91FA](https://github.com/FF91FA) |

[View all upstream contributors](https://github.com/weekdayjast/MiracastReceiver/graphs/contributors)
