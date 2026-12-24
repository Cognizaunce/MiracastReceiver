# UxPlay integration and regression tests

Upstream notes, 2026-11-08. Based on main at `d35bee9` and the v1.2.13 + UxPlay implementation verified on test TV 116.

> In this fork the package name is `com.cognizaunce.miracastreceiver`, so it installs next to upstream's app instead of updating it.

## Changes

- Keeps the native session, subtitles, mirror viewport, Surface ownership and BRAVIA_VH22 VP9 fixes.
- Fixes the EGL window staying in use after iPhone mirroring, which stopped Android Miracast from showing: display targets are published per protocol, the whole render pipeline is released at the end, and stop notices from the old protocol are filtered.
- The first mirror decodes into an internal texture until the activity window is ready, so the SPS/PPS and first keyframe (sent only once) are not lost. Old sessions that gave up their display target still pause decoding.
- Keeps the legacy decoder initialization fallback of PR #43; the reverted PRs #41/#42 are not included.
- `UxPlayTestReceiver` became `UxPlayReceiver`, the build switch is `-PuseUxPlay`, and no test suffix is added to the advertised name.
- Removes the temporary native playback-info snapshot/response probe and long candidate track logs. Errors, key lifecycle events and real resolutions are still logged; Android debug logs are filtered to INFO and above.
- The default device name comes from language resources. Existing pairing keys are kept: on first start `uxplay-test.pem` is copied to `uxplay.pem`, so app data does not have to be cleared.
- Completes missing service status, Miracast, default TV name and sender subtitle strings in the existing languages, and checks resource keys and format placeholders.

## Build

```bat
gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug -PbuildArm32 -PuseUxPlay --offline
```

This was version `1.2.15`, versionCode 23. The UxPlay native build supports ARM32 and ARM64 on Android 6 and above. Without `-PuseUxPlay` the original Kotlin receiver is used.

## v1.2.15 device tests

- Xiaomi gallery DLNA: the SOAPAction header is case-insensitive, and ConnectionManager and RenderingControl return the correct SOAP namespace. Gallery photos were confirmed on a MIX 2S receiver.
- Portrait video from the iOS gallery: AirPlay reuses the mirror black-bar detection and scales by the visible picture when rotated, instead of shrinking it with the encoded bars.
- Sharpness after rotation: the first and later resolution updates are passed to the UxPlay backend instead of a fixed 1920x1080. After reconnecting, the MIX 2S received 1080x2160 H.264 and the user confirmed a sharper picture.
- An update does not change the iPhone's current stream; stop casting and reconnect. The native library is the v1.2.14 build.

## Suggested test order

1. **Discovery and name:** the phone finds the configured TV name; disconnect, reconnect and check again after renaming.
2. **Mirroring:** portrait, landscape and rotated, without cropping and with sound; connect again after ending.
3. **YouTube:** cast directly, switch videos, pause/resume and seek in the middle; then mirror first and play YouTube.
4. **Subtitles and quality:** switch language and turn subtitles off on the phone. Judge quality by the TV's video info or decoder log; following the phone's chosen resolution is not implemented.
5. **Ads:** test skipping by hand and waiting without touching anything. Record whether the main video starts by itself; do not count a manual recovery.
6. **UI language:** check several languages, including the home screen status and the player's subtitle messages, for wrong English fallbacks or placeholders.

Starting the main video after an ad, following manual quality choices and audio-only receiving still need separate work and are not marked as fixed here. Report the time and symptom of each test so they can be matched with the logs.

## Sources

Native dependencies, patches and licenses are recorded in the [UxPlay NOTICE](app/src/uxplay/NOTICE.md).
