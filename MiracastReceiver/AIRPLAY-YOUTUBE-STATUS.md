# YouTube over AirPlay: test progress and open issues

Upstream notes, updated 2026-11-07. Related report: [Issue #34](https://github.com/weekdayjast/MiracastReceiver/issues/34).

## Scope

Debugging results for casting from the iPhone YouTube app to Android TV over AirPlay. They separate verified fixes, features that still need regression tests, and unsolved problems.

- Baseline: v1.2.13 (`cfbd055`) with the UxPlay protocol layer.
- Verified device: Sony BRAVIA_VH22, ARM32, test TV `192.168.2.116`.
- Test project: `_release/uxplay-v1.2.13-baseline/MiracastReceiver` in the repository root.
- Latest package: `_release/miracast-v1.2.13-uxplay-configured-name-arm32.apk`, version name `1.2.13-uxplay-base`.

The results apply to that test project and package only. They do not mean that every fix is in the main project or a release, or that other TVs were verified. Projects, packages and logs under `_release` are local to upstream's developer and are not in version control.

## Architecture

UxPlay handles AirPlay discovery, connections, requests and HLS sessions. An Android player renders the video; UxPlay does not replace the player.

- YouTube HLS video: played by Media3, with adaptive quality and subtitle tracks.
- Other video URLs: keep v1.2.13's Android MediaPlayer path and fall back to Media3 for some unsupported or malformed media.
- Screen mirroring: decoded and shown by the integrated mirror pipeline, separately from HLS playback.

So Media3 is still required; this is not "UxPlay only".

## Fixed or verified for the given case

| Problem | Current handling | Verification and limits |
| --- | --- | --- |
| Black screen, progress bar only, or "something went wrong / video unavailable" | UxPlay integrated on the v1.2.13 baseline; HLS goes to a compatible player | User confirmed normal playback; ad transitions are listed separately below |
| Error when switching to another video after a successful one | UxPlay manages the session and later play requests | User confirmed playback and switching; more consecutive switches need testing |
| Some property requests during ad changes crashed the process and dropped AirPlay | Native patch 0011 accepts property requests after the current video was removed instead of asserting | Fixes the identified request-order crash, not every ad transition |
| The receiver ended the session when a video or ad finished naturally | After the player ends, keep the final position, duration, paused and ready state; do not stop at once or publish `duration=-1` | This disconnect path was removed; the main video may still not start after an ad |
| Mirrored content enlarged and cropped | Read the current EGL window size on every render, so an old viewport is not used after a Surface resize | Fixed for mirror Surface size changes; other devices and rotations need testing |
| Stutter and VP9 decoder errors on quality changes | On BRAVIA_VH22, `OMX.MTK.VIDEO.DECODER.VP9` is not reused across resolutions; the decoder is rebuilt | Logs confirm 720p/1080p switching and rebuilding; specific to this model |
| Sound without a picture | The Surface published by PlayerActivity now has an owner, so an old page cannot clear the new page's Surface; HLS regularly checks its output target | User confirmed the picture is back; first frame logged |
| Quality limited by a fixed cap or forced maximum bit rate | HLS clears fixed video size and viewport limits and no longer forces the maximum bit rate, restoring adaptive selection | 1440p and 2160p appeared in decoder logs; not guaranteed for every source or network |
| AirPlay name differs from the setting | Test suffix removed; the configured device name is used, and changes refresh AirPlay and RAOP discovery | Confirmed with a configured living room name; the native internal metadata name keeps its startup value (see below) |

## Implemented, full regression still needed

### Subtitle selection from the phone

1. Parse the subtitle language, name and on/off state from the phone's `selectedMediaArray`.
2. Pass them to the Android player through native patch 0012 and a JNI callback.
3. Media3 selects the matching track and shows it in a separate subtitle view; turning subtitles off clears it.

Subtitles are off by default and follow the phone. The TV's default language is not forced and other languages are never substituted. Audio track selection does not override the subtitle choice.

Six unit tests of the selection policy and four protocol callback checks (Chinese, English, audio-only update, subtitles off) are done, and real casting logs received a subtitle language. Still to check: that subtitles are visible and in sync, including after switching videos, ads and seeking. Without an available track nothing can be shown.

### Seeking

One report of "stuck after seeking" was a jump to about 36:40 in a 36:51 video. The log shows about 3 seconds of buffering, then playback and a normal end. The user confirmed having seeked near the end and that playback worked afterwards.

It was not confirmed as a permanent hang. Seeking in the middle, repeated forward/back and seeking at high resolution still need testing.

## Open issues

### 1. The main video does not reliably start after an ad

**Symptom:** without tapping "Skip ad", playback may stop when the ad ends and never reach the main video. Some older tests also showed errors or disconnects.

The receiver no longer ends the session immediately at a natural end, but the automatic transition is still not verified.

One key log:

- 21:35:49: the ad ended and the receiver kept its final state.
- The phone then polled and received the final position and duration, rate 0 and the ready state.
- 21:35:54: a stop request arrived from the phone.
- 21:36:09: the long video started.

The user had tapped skip, retried or cast again in between, so this does not prove an automatic transition.

**Next step:** capture the full protocol around the end of an ad without touching the phone, and compare the end event, state queries, playlist removal and next play request. The missing step has to be identified, not guessed from timing.

### 2. Manual quality selection on the phone does not match the TV

**Symptom:** the YouTube menu says that AirPlay does not support advanced options. Sometimes a list of resolutions still appears, but the TV may not follow it. When the phone showed 1080p, the TV's decoder log once showed 2560x1440.

The TV player adapts to the available HLS tracks, bandwidth and decoder. Logs captured while switching 480p -> 1080p -> Auto contained no clear quality control request, and mapping manual choices from the phone to the TV player is not implemented.

- The number on the phone is not the TV's decoded resolution; use the player's input format and output size logs.
- A resolution in the playlist does not mean the player is using it.
- There is no forced maximum bit rate and no fixed 1080p limit; the possible quality depends on the source, network and decoder.

**Capabilities at connection:** UxPlay's `/server-info` declares video, HLS and device information, but no list of 480p/1080p/2160p. The width and height of a mirror connection are not an HLS quality limit either. HLS sources offer qualities through a multivariant playlist.

How YouTube decides to disable the menu is unknown. It cannot be concluded that the receiver reports too few resolutions, or promised that changing a capability bit unlocks the menu.

**Next step:** compare capability responses and quality logs of another receiver with the same phone and video, to see whether the phone sends a request or updates the playlist and whether the selected track changes.

## Integration and compatibility to-do

- Move the useful fixes from the test project into the main project without mixing in the earlier Kotlin protocol/relay experiments; review differences and run regression tests first.
- Test other TVs, ARM64 and other iOS/YouTube versions. One ARM32 TV does not represent every device.
- Test both orders: mirroring first and then YouTube, and YouTube first and then AirPlay, including ads, switching videos and changing between mirroring and video.
- Test consecutive videos, long playback, unstable networks, reconnecting the phone and restarting the receiver service.
- Check rediscovery after renaming while running. Discovery is updated; the native internal metadata name is set again at the next start.
- Check the licenses, source and patches of UxPlay and its dependencies. The test project keeps attribution, but GPLv3 and other requirements must be checked before release; the main repository's MIT label is not enough.

## Suggested regression record

| Case | Pass condition |
| --- | --- |
| Direct playback and consecutive videos | Picture and sound work, no error, no reconnect |
| Ad ends naturally | The main video starts without any manual action and the session stays open |
| Skip an ad | The main video starts without a crash, black screen or disconnect |
| YouTube while mirroring | Correct aspect ratio; no errors when entering ads or returning to video |
| Quality changes | Record input/output sizes; playback recovers without hardware decoder errors |
| Subtitles on/off and language | The TV follows the phone, clears at once when off, and is correct after switching videos |
| Seeking | Recovers or ends normally in the middle, near the end and when repeated |
| Rename and reconnect | The configured name is listed and playback works after reconnecting |

Record the time of each action, the video length, whether you skipped or retried by hand, the real resolution and error logs, so a manual recovery is not mistaken for an automatic one.

## Local evidence (upstream developer only)

Paths are relative to the repository root and exist only on the upstream developer's computer:

| Item | Path |
| --- | --- |
| Test project notes | `_release/uxplay-v1.2.13-baseline/MiracastReceiver/UXPLAY-BASELINE.md` |
| Log: no transition after an ad | `_release/tv116-ad-complete-no-transition.txt` |
| Capture: quality changes on the phone | `_release/tv116-uxplay-quality-control.txt` |
| Latest 1440p input/output record | `_release/tv116-current-resolution-after-rename.txt` |
| Latest build and unit test log | `_release/uxplay-v1213-receiver-name-build.log` |
| Subtitle callback test script | `_release/test-uxplay-subtitle-protocol.cjs` |

## References

- [UxPlay source and HLS notes](https://github.com/FDH2/UxPlay): YouTube HLS receiving and its implementation.
- [Early UxPlay HLS experiment](https://github.com/FDH2/UxPlay/wiki/experimental-version-of-UxPlay-with-support-for-HLS-video-streaming-%28you-tube-movies%29): recorded ad transition limits; historical, not the current state.
- [UxPlay Issue #550](https://github.com/FDH2/UxPlay/issues/550): discusses ending and session handling; not a verified fix for ad transitions here.
- [UxPlay PR #580](https://github.com/FDH2/UxPlay/pull/580): fixes an X11 window problem; not an Android ad transition fix.
- [Apple: HLS multivariant playlists](https://developer.apple.com/documentation/http-live-streaming/creating-a-multivariant-playlist): how sources describe bit rates and resolutions.
