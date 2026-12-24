# Upstream release notes: v1.2.18

> Describes upstream's APKs, not builds of this fork. Huawei Cast+ was removed from this fork.

## Fixes and improvements

- Fixes the conflict between v1.2.17's shared playback sessions and the Huawei Cast+ SDK's audio focus: Cast+ still takes part in session takeover and cleanup, but the SDK manages audio focus itself, so the app's own focus loss callback no longer ends playback at the start. Late callbacks of released focus requests are isolated. Related to #24.
- Merged #50: Miracast discovery recovers after Wi-Fi is re-enabled or an idle P2P group fails; checks are scheduled at startup and the first discovery is delayed to avoid a race during group creation.
- Merged #51: JMGO firmware calls the framework WFD API through the vendor executor. Start and stop use the same path and the asynchronous callback decides the result; permissions on system directories and the Wi-Fi socket are not loosened. General rootless support still depends on the firmware.
- Merged #49: corrects the native library extraction setting for the Miracast helper and the nearby devices permission.
- Logs the AirPlay mirror input size in release builds, to tell the sender's resolution from local scaling.

## Packages

- `armeabi-v7a` for ARM32, `arm64-v8a` for ARM64, `universal` if unsure.
- Package name `top.jast.miracastreceiver`, original release signature, updates v1.2.17 and keeps settings; version `1.2.18`, versionCode `27`, minimum Android 6.0.
- Uses the UxPlay AirPlay backend. The native binaries are unchanged; the source archive is the one from v1.2.16. The app source is in this tag.
- `com.weekd.miracastreceiver`, used on the local test TV, is a separate development package and is not published.

## Verification and known issues

- Seven new audio focus regression tests cover Cast+ taking focus, replacement across protocols, late callbacks, normal focus loss and failed requests.
- The Cast+ development build was installed on 116 (Sony KD-75X85L, Android 12) and the receiver was ready. Connecting a nova 10, continuous playback and switching protocols still need testing; a successful start is not a full casting test.
- While testing sharper AirPlay on 116, half of the screen had inverted colors after mirroring a photo; restarting the TV fixed it. The candidate change with dynamic `SurfaceHolder.setFixedSize()` was withdrawn and is **not in this version**. The cause and long-term stability are unconfirmed, and this is not claimed as fixed.
- #51 still has two open P2 items: cleanup failures/timeouts are not included in the final result, and the vendor executor's success callback may overwrite a P2P failure. See `KNOWN-ISSUES.md`.
- Huawei Cast+ and Google Cast remain experimental; not every sender, TV and protocol was tested.
