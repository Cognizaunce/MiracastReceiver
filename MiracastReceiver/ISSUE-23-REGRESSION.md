# Issue #23 regression tests

Upstream issue: https://github.com/weekdayjast/MiracastReceiver/issues/23

## Automated tests

Run in the MiracastReceiver directory:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug -PbuildArm32
```

- AirPlayLifecycleTest: mDNS ADVERTISING / DISABLED / ERROR during playback does not override the session state or close the player; a real session end is reported only once; a dropped probe connection does not close the player; the next connection works.
- RtspTeardownTest: a video resolution change keeps the audio and session; removing the last video stream or all listed streams keeps the session so it can be set up again; only a full session TEARDOWN stops everything.

## Sony BRAVIA / iPhone device steps

1. Start mirroring and check picture and sound. Change the casting resolution repeatedly: the player must not close or keep reopening, the picture must recover and the sound must work.
2. Do the same with a video-only mirror session and check that it recovers after the last video stream is removed and added again.
3. Keep the phone's picture static, send the TV player to the background and return, or rotate the picture. The picture must come back without another resolution change: at once if keyframes are cached, otherwise at the sender's next keyframe.
4. End mirroring on the phone: the player closes, the audio stops and a new connection works.
5. Switch to a full-screen AirPlay URL video and back to mirroring: the two decoders must not use the Surface at the same time.
6. While audio plays and the player is not visible, tap "Stop casting" in the notification: the sound stops, the player closes and the receiver service stops. Casting works again after reopening the app. Tapping the notification itself opens the app.
7. Compare the mDNS deviceid, the address prefix of the RAOP service name, deviceID / macAddress in GET /info and deviceid in /server-info. All must be the same persistent ID, and stay the same after re-registration, Wi-Fi Direct changes and app restarts (unless app data is cleared).

The fix derives the AirPlay identity from the existing persistent UUID as a local unicast address, instead of the current network MAC. The ID changes once after the update and then stays stable.
