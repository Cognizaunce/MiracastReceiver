# Known issues recorded upstream

"116" is upstream's test TV, a Sony KD-75X85L.

## 116: black screen from iPad mini 2 / iOS 12.5.8 when 4K mirroring is advertised (open)

Recorded 2026-12-16. Receiver: 116 (Sony KD-75X85L), v1.2.20, UxPlay backend, including local commit `4deb1c5`. Sender: iPad mini 2, iOS 12.5.8, screen mirroring, User-Agent `AirPlay/387.2`.

When the receiver advertises 3840x2160, the iPad opens the IPv6 AirPlay control and video TCP connections and the player appears, but the screen is black. The log shows `mirror running: 1`, but no video size, codec or decoder start. Stopping and reconnecting does not help.

An isolated build that advertised 1920x1080 restored the picture. The log at 22:18:16 shows 810x1080 H.264 input and a first frame decoded by `OMX.MTK.VIDEO.DECODER.AVC`. That build passed Release Lint and 185 unit tests.

This only shows that the advertised resolution affects this device; the protocol cause is unknown. It does not prove that the TV cannot decode 4K or that the iPad is too slow. Next: compare the handshake and first video packets for both sizes and check how old iOS versions negotiate, then decide between per-client handling and a compatibility option.

The 1080p limit was withdrawn at the user's request and 4K advertising restored, keeping the DLNA discovery, gallery and UIBC fixes. The experiment was not committed to main. The issue is still open and the black screen can return on old iPads.

The logs are in upstream's local workspace: `_review55-14b73cd/moon116/ipad-mini-black.log`; the 1080p comparison build is in `_review55-14b73cd/ipad1080/`.

## PR #51: stop/cleanup results and asynchronous state (P2, open)

Recorded 2026-11-29. Source: PR #51, reviewed commit `c23844d`, merge commit `6004019`.

1. The disable path of `WfdSystemMain.kt` does not include failures, exceptions and timeouts of `clearLocalServices` / `removeGroup` in the result, so a `success` written earlier by `setWFDInfo` may remain. It should publish the final result after all required cleanup, with tests for failures and timeouts.
2. In the `wifi_display_on=1` branch of `CastReceiverService.kt`, the vendor executor's asynchronous success callback checks only `!stopping && ok` and may overwrite a `p2pFailure` that happened meanwhile (Wi-Fi off, group creation failed). The failure should win, with tests for network changes during the callback.

## 116: half of the screen had inverted colors after mirroring a photo (needs device retest)

On 2026-11-29, while testing sharper AirPlay mirroring on 116, a line appeared in the middle of the screen with one half normal and the other inverted. Restarting the TV fixed it. That candidate called `SurfaceHolder.setFixedSize()` dynamically, switching the RGB Surface buffer between `998x2160` and `3840x2160` with the iPhone mirror. A system screenshot after the restart had correct colors, and the logs do not show whether the fault was in decoding, composition or the panel.

The uncommitted buffer size change was withdrawn: the display buffer follows the layout again, and the `AirPlayDisplay` input size log stays. The reverted build runs normally on 116. The cause and the long-term stability still need checking, and the sharper AirPlay output is not finished. v1.2.18 does not include the dynamic buffer change and does not claim to fix the inverted colors.

## 116: AirPlay mirror output is downsampled, and the resolution label (open)

Recorded 2026-11-30. Environment: 116 (Sony KD-75X85L, Android 12), v1.2.18 build with the old package name, UxPlay backend, iPhone screen mirroring.

The page shows "source 998x2160, display 499x1080". Measured values:

| Layer | Size | Evidence |
| --- | --- | --- |
| Mirror input and decoding | 998x2160 | `AirPlayDisplay` input log, `VideoRenderer` and system media metrics |
| App UI | 1920x1080 | `mOverrideDisplayInfo` in `dumpsys display` |
| Actual EGL output buffer | 499x1080 | `VideoPipeline` viewport log; SurfaceFlinger `activeBuffer=[499x1080:512,RGBx_8888]`, where 512 is the stride |
| Physical panel | 3840x2160 | `mBaseDisplayInfo` in `dumpsys display` |

The UxPlay renderer draws the decoded picture through `VideoPipeline` into a buffer that follows the SurfaceView layout. In a 1080p UI, portrait mirroring fits into 499x1080, so it is downsampled first and then enlarged by the TV, losing detail. The problem is in this project's OpenGL -> Android Surface -> composition path; the evidence does not point to a UxPlay protocol or decoding fault.

`PlayerActivity.currentDisplaySize()` reads the View's size, so "display resolution" means the rendered area in the UI, not the panel. Mirror input, render buffer and panel size should be clearly separated later; changing the number alone does not remove the downsampling.

The earlier `SurfaceHolder.setFixedSize()` approach was withdrawn because of the inverted colors and must not simply be restored. A safe high-resolution output needs testing with orientation changes, opening/closing photos, reconnecting and long playback, and the trigger of the inverted colors must be found. This entry only records the problem; the rendering is unchanged.
