# Miracast Receiver - development and debugging guide

An Android TV app that receives casts from Android phones, iPhones, Windows PCs and Macs.

## Supported protocols

- **AirPlay** (iPhone/iPad/Mac)
- **DLNA/UPnP** (all platforms)
- **Miracast/WFD** (Windows wireless display, Android screen casting) - needs root on some devices, see [ROOT-SETUP.md](ROOT-SETUP.md)

## Build

### Requirements

- Android Studio 2026.1+
- Android SDK API 36
- JDK 17+
- Gradle 8.11.1

### Debug APK

Run in the `MiracastReceiver` directory:

```bash
# Linux/Mac
./gradlew assembleDebug

# Windows
gradlew.bat assembleDebug

# 32-bit devices only
gradlew.bat assembleDebug -PbuildArm32
```

The APKs are in `app/build/outputs/apk/debug/`:

```
app-armeabi-v7a-debug.apk    32-bit ARM
app-arm64-v8a-debug.apk      64-bit ARM
app-universal-debug.apk      both
```

A single-architecture build creates only that architecture's APK.

### Release APK

```bash
./gradlew assembleRelease
```

**Note:** a release APK must be signed before it can be installed. Without a signing configuration the build creates unsigned APKs (`*-unsigned.apk`) in `app/build/outputs/apk/release/`. Use the debug APK for testing.

### Clean

```bash
./gradlew clean
```

This deletes the whole build directory, including any APKs kept in it.

## Install

The examples use the 32-bit APK; replace the file name if needed.

### Method 1: USB

1. Enable **Developer options** and **USB debugging** on the Android TV
2. Connect the TV to the computer with a USB cable
3. Install:

```bash
adb install -r app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk
```

`-r` replaces an installed version. Without it, installing over an existing version fails.

### Method 2: Wi-Fi (recommended)

First connection (needs USB):

```bash
adb tcpip 5555
```

Unplug the cable, look up the TV's IP address under Settings > Network, then connect and install:

```bash
adb connect 192.168.x.x:5555
adb -s 192.168.x.x:5555 install -r app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk
adb disconnect 192.168.x.x:5555
```

### Method 3: file manager

Copy the APK to a USB drive, plug it into the TV and open it with the TV's file manager.

### Common installation errors

**Signature conflict** - `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: uninstall the old version first.

```bash
adb uninstall com.cognizaunce.miracastreceiver
```

**Not signed** - `INSTALL_PARSE_FAILED_NO_CERTIFICATES`: you installed an unsigned release APK. Use the debug APK or configure signing.

**Device not connected** - `error: no devices/emulators found`: check with `adb devices`. You should see:

```
List of devices attached
192.168.x.x:5555    device
```

## Logs

```bash
# Clear old logs before a new session
adb logcat -c

# This app only
adb logcat | grep "miracastreceiver"

# Casting
adb logcat | grep -i "DLNA\|AirPlay\|Miracast"

# Player
adb logcat | grep -i "PlayerActivity\|ExoPlayer"

# Combined (recommended)
adb logcat | grep -i "miracastreceiver\|DLNA\|AirPlay\|PlayerActivity\|ExoPlayer"

# Errors and warnings only
adb logcat *:W

# Save to a file (stop with Ctrl+C), or watch and save at the same time
adb logcat > logcat.txt
adb logcat | tee logcat.txt

# A specific device
adb -s 192.168.x.x:5555 logcat | grep "miracastreceiver"
```

Unfiltered `adb logcat` prints a huge amount of text. To collect logs for a bug report, follow [ADB-LOGS.md](ADB-LOGS.md).

## Finding errors

### Casting fails

```bash
adb logcat -c
adb logcat | grep -i "SetAVTransportURI\|DLNA SetURI\|PlayerActivity\|Error\|Exception"
```

Then cast and copy the errors. Look for:
- `DLNA SetAVTransportURI: <URL>` - the media address being cast
- `PlayerActivity: Playing media: <URL>` - the address the player received
- `Error` / `Exception` - the stack trace

### The player reports an error

```bash
adb logcat | grep -i "ExoPlayerImplInternal\|PlaybackException\|PlayerActivity.*Error"
```

| Error | Cause | Status |
|---|---|---|
| `Cleartext HTTP traffic to ... not permitted` | Android 9+ blocks HTTP by default | Fixed with `android:usesCleartextTraffic="true"` |
| `UnrecognizedInputFormatException: None of the available extractors could read the stream` | HLS library missing or HLS not detected | Fixed: `media3-exoplayer-hls` added and `.m3u8` detected |
| `ClassNotFoundException: androidx.media3.exoplayer.hls.HlsMediaSource$Factory` | HLS library missing | Fixed: dependency added in `build.gradle.kts` |

### Miracast/WFD is not discovered

```bash
adb logcat | grep -i "WifiDirect\|WFD\|Miracast\|P2P"
```

Check that Wi-Fi Direct started, the WFD info was set and the permissions were granted. Typical output:

```text
✅ WFD Info set successfully!
```

or:

```text
❌ SecurityException: setWFDInfo needs a system permission
```

### The app crashes

```bash
adb logcat | grep -E "FATAL|AndroidRuntime"
```

### Emby casts an empty URI

```bash
adb logcat | grep -i "SetAVTransportURI\|Empty URI\|Request body"
```

The full SOAP request in the log shows the format Emby used.

## Useful commands

```bash
adb shell ps | grep miracastreceiver                                         # process
adb shell pm list packages | grep miracastreceiver                           # package
adb shell am force-stop com.cognizaunce.miracastreceiver                     # stop
adb shell am start -n com.cognizaunce.miracastreceiver/.ui.MainActivity      # start
adb uninstall com.cognizaunce.miracastreceiver                               # uninstall
adb shell netstat | grep 7000                                                # AirPlay port
adb shell netstat | grep 8080                                                # DLNA port
adb shell netstat | grep 7236                                                # WFD RTSP port
adb shell getprop | grep "ro.product"                                        # device info
adb shell dumpsys wifip2p                                                    # Wi-Fi Direct state
adb shell top | grep miracastreceiver                                        # CPU
adb shell dumpsys meminfo com.cognizaunce.miracastreceiver                   # memory
adb shell dumpsys netstats detail                                            # network traffic
```

Screenshot and screen recording (stop recording with Ctrl+C):

```bash
adb shell screencap -p /sdcard/screenshot.png && adb pull /sdcard/screenshot.png
adb shell screenrecord /sdcard/demo.mp4
adb pull /sdcard/demo.mp4
```

## Android Studio

- **Wireless debugging:** once the device is connected through ADB, it appears in the device list.
- **Breakpoints:** set them in the code, press **Debug**, then use the app until one is reached.
- **Logcat window:** filter by package name, search, set the log level and export logs.

## Release checklist

- [ ] AirPlay from an iPhone
- [ ] DLNA from a video app
- [ ] Emby
- [ ] Miracast from Windows and Android
- [ ] Landscape video
- [ ] Portrait video (should not rebuffer repeatedly)
- [ ] HLS streams (.m3u8)
- [ ] Plain HTTP streams
- [ ] Playback controls (play, pause, stop, seek bar)
- [ ] Volume
- [ ] Playback speed
- [ ] Memory leaks
- [ ] No large number of errors in the log

## Reporting a problem

Include the device model, Android version and app version; the exact steps and the sending app/protocol; the full log, especially Error/Exception parts; and a screenshot or recording.

## References

- [Android ADB documentation](https://developer.android.com/studio/command-line/adb)
- [ExoPlayer documentation](https://exoplayer.dev/)
- [DLNA/UPnP specifications](http://www.upnp.org/)
- [AirPlay](https://developer.apple.com/airplay/)
- [Wi-Fi Display specification](https://www.wi-fi.org/discover-wi-fi/wi-fi-display)
