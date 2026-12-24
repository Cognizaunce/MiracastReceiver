# Miracast Receiver - Android project

The Android Studio / Gradle project of the receiver app. See the [main README](../README.md) for features and usage, and [DEVELOPMENT.md](../DEVELOPMENT.md) for building, installing and debugging.

## Build

Needs JDK 17+, Android SDK API 36 and Gradle 8.11.1 (downloaded by the wrapper).

```bash
./gradlew assembleDebug                  # all architectures
./gradlew assembleDebug -PbuildArm32     # 32-bit ARM only
./gradlew testDebugUnitTest              # unit tests
./gradlew installDebug                   # install on the connected device
```

APKs are in `app/build/outputs/apk/`.

## Structure

```
app/src/main/
├── java/com/cognizaunce/miracastreceiver/
│   ├── MiracastApp.kt     Application class
│   ├── airplay/           AirPlay receiver, decoding and handshake
│   ├── cast/              experimental Google Cast media receiver
│   ├── discovery/         mDNS advertising and device information
│   ├── dlna/              DLNA/UPnP renderer, SSDP and HTTP servers
│   ├── miracast/          Miracast/WFD session, RTP, TS demuxing, audio/video output
│   ├── receiver/          start on boot
│   ├── service/           background service and playback sessions
│   ├── settings/          TV name setup from a phone
│   ├── signaling/         message definitions
│   ├── ui/                main screen, player and settings menu
│   └── util/, utils/      helpers
├── java/io/github/jqssun/airplay/   optional UxPlay integration
├── cpp/                   ALAC, FairPlay and WFD control helper
└── res/                   layouts, strings and drawables
```

## Notes

- [AIRPLAY-UXPLAY.md](AIRPLAY-UXPLAY.md) - the optional UxPlay backend and its tests
- [AIRPLAY-YOUTUBE-STATUS.md](AIRPLAY-YOUTUBE-STATUS.md) - YouTube over AirPlay
- [GOOGLE-CAST.md](GOOGLE-CAST.md) - Google Cast scope and testing
- [MIRACAST-ROTATION.md](MIRACAST-ROTATION.md) - Miracast rotation and resolution
- [KNOWN-ISSUES.md](KNOWN-ISSUES.md) - known issues recorded upstream
