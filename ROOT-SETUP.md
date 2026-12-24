# Miracast root setup (Windows wireless display)

> Tested receiver: Xiaomi MIX 2S (polaris, SDM845) with MIUI V9 / Android 8.0 and MIUI's built-in root
> Sender: Windows 11 (`MSMiracastSource/10.00.26100`)

This guide explains how to make a **rooted Android device** discoverable through Windows "Connect to a wireless display" and receive its picture.

> **First check whether your device needs root.** TVs with built-in screen mirroring (tested on a Sony BRAVIA 4K VH22 / Android 12)
> already broadcast the WFD IE, so the app can take over Miracast sessions without root, and Windows and Android phones find it directly.
> Check the Wi-Fi Display setting in step 1 below. If the system already offers receiving, and Windows can find and connect to this app, you do not need root.
> The "allow connection?" prompt on the TV is the system's Wi-Fi Direct authorization; just accept it.

## Why root is needed (devices without built-in mirroring)

Windows finds wireless displays by scanning Wi-Fi beacons / probe responses for the **WFD IE** (Wi-Fi Display information element). Only the system's `wpa_supplicant` can broadcast it, and an app has to set it with:

```kotlin
WifiP2pManager.setWFDInfo(channel, wfdInfo, listener)
```

That method needs `android.permission.CONFIGURE_WIFI_DISPLAY`, a **signature**-level permission that normal apps can never hold. Observed log:

```
SecurityException: Wifi Display Permission denied for uid = 10392
    at android.net.wifi.p2p.WifiP2pManager.setWFDInfo(WifiP2pManager.java:1331)
```

The workaround is to use root to talk directly to `wpa_supplicant`'s control socket, bypassing the framework's permission check. The app bundles `libwfdctl.so` for this (source: `app/src/main/cpp/wfdctl.c`), which `WfdRootHelper` starts through `su`.

On devices without built-in mirroring, **this feature does not work without root**. Other cast methods (AirPlay / DLNA) are not affected.

## Requirements

Check first whether Wi-Fi Display is already on. The later requirements matter only if you need root injection.

**1. Check whether Wi-Fi Display is on (no root needed)**

```bash
adb shell settings get global wifi_display_on
```

- `1`: the system's Wi-Fi Display setting is on. Start the app and press `Win + K` in Windows to see whether it is found and connects. If the system can receive and the connection works, you do not need root.
- `0`: the setting is off. If the system settings have a "screen mirroring / wireless display / Miracast" receiver option, turn it on and check again.
- `null`: the system does not define this setting. That alone does not mean Wi-Fi Display is unsupported; check the manufacturer's mirroring settings and whether the device is actually discovered.

This value only reflects a system setting. It does not prove that the device can receive or is broadcasting the WFD IE. If the system has no usable receiver, continue with the root requirements below.

With several ADB devices connected, use `adb -s <serial> shell settings get global wifi_display_on` to choose the receiver.

**2. Working root**

```bash
adb shell "su -c 'id'"
```

The output should contain `uid=0(root)`.

**3. wpa_supplicant built with Wi-Fi Display support**

```bash
adb shell "su -c 'grep -ac WFD_SUBELEM /vendor/bin/hw/wpa_supplicant'"
```

Any non-zero result means it is supported. On older devices `wpa_supplicant` may be in `/system/bin/`.

**4. A wpa_supplicant control socket**

```bash
adb shell "su -c 'ls /data/misc/wifi/sockets/ /data/vendor/wifi/wpa/sockets/ 2>/dev/null'"
```

You should see `p2p0`. Newer Android versions use `/data/vendor/wifi/wpa/sockets/`, older ones `/data/misc/wifi/sockets/`. The app checks both.

## Usage

1. Install and start the app, and **grant root** when the system asks
2. The app then creates a Wi-Fi Direct group, injects the WFD IE and waits for Windows
3. In Windows press `Win + K` and choose this device (it has the same name as for AirPlay / DLNA)
4. The first connection has to be confirmed on the receiver

Log of a successful connection:

```
WfdRootHelper: WFD: sink IE injected via /data/misc/wifi/sockets/p2p0 (control port 7236)
WfdServer: WFD: connected to source at 192.168.49.163:7236
WfdSessionHandler: WFD: negotiated mode = 1920x1080p60
RtpReceiver: First RTP packet: 1328B payloadType=33 payload=1316B
```

## Manual injection (for debugging)

If the app cannot inject the IE, you can do it with the diagnostic tool in [tools/](tools/). Cross-compile it with the NDK (this example is 64-bit; use the `armv7a-linux-androideabi21-clang` compiler for a 32-bit device):

```bash
/path/to/ndk/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android21-clang tools/wfdprobe.c -o tools/wfdprobe
```

Push and run it:

```bash
adb push tools/wfdprobe /data/local/tmp/ && adb shell "chmod 755 /data/local/tmp/wfdprobe"
```

```bash
adb shell "su -c '/data/local/tmp/wfdprobe /data/misc/wifi/sockets/p2p0 \"SET wifi_display 1\" \"WFD_SUBELEM_SET 0 000600111c440032\"'"
```

`000600111c440032` is the WFD device information subelement:

| Field | Value | Meaning |
|------|-----|------|
| Length | `0006` | 6 bytes follow |
| Device information | `0011` | bits 0-1 = 01 primary sink, bits 4-5 = 01 session available |
| Control port | `1c44` | 7236 (standard WFD RTSP port) |
| Maximum throughput | `0032` | 50 Mbps |

Check that it was written:

```bash
adb shell "su -c '/data/local/tmp/wfdprobe /data/misc/wifi/sockets/p2p0 \"WFD_SUBELEM_GET 0\" \"GET wifi_display\"'"
```

> **Note:** with SELinux enforcing, `wpa_supplicant`'s **reply** is blocked (`avc: denied { sendto } ... tcontext=u:r:su:s0`), but **the command itself was delivered and took effect**. To see replies, temporarily run `setenforce 0`, and be sure to restore `setenforce 1` afterwards.

## Stop advertising

The WFD IE and P2P group live in `wpa_supplicant` (a system process) and **do not disappear when the app is uninstalled**. The app removes them on a normal exit. To clean up leftovers by hand:

```bash
adb shell "su -c '/data/local/tmp/wfdprobe /data/misc/wifi/sockets/p2p0 \"SET wifi_display 0\" \"P2P_GROUP_REMOVE p2p0\"'"
```

The easiest way is to **turn Wi-Fi off and on again**, or restart the device.

## Implementation notes

Facts confirmed while debugging. Keep them in mind before changing the related code.

**1. The RTSP connection goes the opposite way from what you would expect**

In WFD **the source (Windows) is the RTSP listener**, and the sink must connect to port 7236 on the source. If the sink also just listens, both sides wait about 60 seconds and time out (Windows shows a connection failure).

**2. The sink has to send M2 / M6 / M7**

```
M1  Source -> Sink   OPTIONS
M2  Sink   -> Source OPTIONS          <- sent by the sink
M3  Source -> Sink   GET_PARAMETER    <- must answer wfd_client_rtp_ports
M4  Source -> Sink   SET_PARAMETER
M5  Source -> Sink   SET_PARAMETER (wfd_trigger_method: SETUP)
M6  Sink   -> Source SETUP            <- sent by the sink
M7  Sink   -> Source PLAY             <- sent by the sink
```

In M3 Windows asks for 27 capabilities at once (including `wfd2_*`, `intel_*` and `microsoft_*` private extensions), but it **accepts an answer with only the 7 standard ones**, so the private extensions are not required.

**3. `wfd_presentation_URL` has two values**

The format in M4 is `rtsp://<ip>/wfd1.0/streamid=0 none`. **Use only the first.** Putting the whole string in the SETUP request line adds an extra part, and Windows drops the connection as malformed.

**4. The video is MPEG-2 TS, not raw H.264**

The RTP payload type is **33 (MP2T)**. Each packet is 1328 bytes = a 12-byte RTP header + 7 x 188-byte TS packets. The TS must be demuxed (PAT -> PMT -> video PID -> PES) to get the H.264.

**5. Do not play this stream with a media player**

In testing, ExoPlayer's `ProgressiveMediaSource` added **more than 10 seconds of delay**: it treats the live stream as an on-demand file starting at 0, has no concept of a live edge, and plays at the same 1x rate as data arrives, so it never catches up. Instead, send access units directly to `MediaCodec`, decoding on arrival and showing frames once decoded.

## Latency

End-to-end latency of the current implementation is about **60-130 ms**:

| Stage | Typical time |
|------|---------|
| Windows screen capture + H.264 encoding | 30-60 ms |
| Waiting for one frame's PES (equal to the frame interval) | 16 ms @60fps |
| Wi-Fi Direct transfer | 5-20 ms |
| MediaCodec decoding + display | 20-50 ms |

This is fine for browsing, documents or a reference screen, but **noticeably uncomfortable for games or video editing**. That is a limit of Miracast itself; no implementation can remove the Windows encoder's share.

## Troubleshooting

**Windows does not find the device**

Check in order: is root granted -> does `WFD_SUBELEM_GET 0` return the value you set -> does the P2P group exist (`ip addr show p2p0` should show `192.168.49.1`).

**It disconnects a few seconds after connecting and nothing happens on the receiver**

This is usually a failed RTSP negotiation. Check the log to see which M message it stops at:

```bash
adb logcat -s WfdSessionHandler WfdServer RtpReceiver
```

**The picture is corrupted**

Look at the packet loss statistics in the log. If `lost` keeps growing, the Wi-Fi Direct link is poor. You can lower the bit rate by changing the CEA bitmap in `WfdSessionHandler.VIDEO_FORMATS` to 720p60 (`0x00000040`).

**Windows still finds the device after the app is uninstalled**

See "Stop advertising" above: the state lives in a system process and does not go away with the app.
