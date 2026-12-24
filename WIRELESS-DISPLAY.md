# Windows wireless display (Miracast) background

> Early background notes. For current setup, root requirements and protocol details see [ROOT-SETUP.md](ROOT-SETUP.md).

## Components

- `WifiDirectManager.kt` - Wi-Fi Direct (P2P) group, service discovery and connections
- `WfdServer.kt` - finds the source and starts the WFD RTSP session (port 7236)
- `WfdSessionHandler.kt` - RTSP session (OPTIONS / GET_PARAMETER / SET_PARAMETER / SETUP / PLAY / PAUSE / TEARDOWN)
- `RtpReceiver.kt` - RTP receiving; `TsDemuxer.kt` extracts the video and audio

Permissions in `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES" />
<uses-feature android:name="android.hardware.wifi.direct" android:required="false" />
```

## Limits for normal apps

A normal Android app **cannot fully act** as a system-level Wi-Fi Display sink:

1. **Broadcasting the WFD IE.** Windows discovers Miracast receivers through the WFD IE in Wi-Fi beacons/probe responses. Only system services can add it; apps cannot access low-level Wi-Fi frames.
2. **System APIs.** `WifiP2pManager.setWFDInfo()` and changing the P2P device name need system permissions. Without them the call throws `SecurityException`:

   ```java
   WifiP2pWfdInfo wfdInfo = new WifiP2pWfdInfo();
   wfdInfo.setWfdEnabled(true);
   wfdInfo.setDeviceType(WifiP2pWfdInfo.WFD_SOURCE);  // or WFD_PRIMARY_SINK
   wfdInfo.setSessionAvailable(true);
   wfdInfo.setControlPort(7236);  // RTSP port
   wfdInfo.setMaxThroughput(50);  // Mbps
   WifiP2pManager.setWFDInfo(channel, wfdInfo, listener);  // needs a system permission
   ```

3. **Built-in receivers.** Android TV often already has a Cast/Miracast receiver that a third-party app can hardly replace.

## How Windows discovers a wireless display

1. Windows scans the Wi-Fi environment.
2. It checks beacons/probe responses for the **WFD IE**, which contains the device type (source/sink), RTSP port, supported codecs and session management capabilities.
3. If it finds a WFD sink, it shows it in the "Connect" list.

## Options

1. **A device that already broadcasts the WFD IE:** the app takes over the session without root.
2. **Root:** the app injects the WFD IE through `wpa_supplicant`. See [ROOT-SETUP.md](ROOT-SETUP.md).
3. **System app:** sign it with the platform key to get the system permissions.
4. **Manual pairing (for testing):** enable Wi-Fi Direct in the Android TV settings. In Windows go to Settings > Devices > Bluetooth & other devices > Add device > "Wireless display or dock" and choose the device.
5. **Another protocol:** AirPlay (iPhone/iPad/Mac) or DLNA/UPnP (Windows Media Player, VLC and others), which do not need the WFD IE.

The system setting can also be switched on with ADB, but that alone does not make a device broadcast the WFD IE:

```bash
adb shell settings put global wifi_display_on 1
```

## Testing

```bash
adb shell dumpsys wifip2p
adb shell ps | grep miracastreceiver
adb logcat | grep "WifiDirect\|WFD\|Miracast"
```

## References

- [Wi-Fi Display Technical Specification](https://www.wi-fi.org/discover-wi-fi/wi-fi-display)
- [Android Wi-Fi P2P API](https://developer.android.com/guide/topics/connectivity/wifip2p)
- [RTSP RFC 2326](https://tools.ietf.org/html/rfc2326)
- [RTP RFC 3550](https://tools.ietf.org/html/rfc3550)
