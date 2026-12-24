# Collecting logs with ADB

Use this guide when the device is not found, disconnects, shows a black screen, plays sound without a picture, crashes, or starts the screensaver during playback.

**Collect logs from the receiver first** (the TV, box or Android device running Miracast Receiver). The sender is the phone or computer that starts the cast. Sender logs or a screenshot of an error are not enough on their own.

Normal log collection does not need root. Note the installed app version, the device and the steps first. If the problem has already happened, export the current log before clearing anything.

## 1. Prepare ADB

1. Download and extract Google's official [SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools). You do not need Android Studio.
2. On the receiver, open Settings > About and tap the build number repeatedly to enable developer options. Then turn on "USB debugging", or the manufacturer's "ADB / network debugging". The location varies by device.
3. Open a command line in the extracted `platform-tools` folder.

The examples use the **Windows Command Prompt (CMD)**: type `cmd` in that folder's Explorer address bar and press Enter. In PowerShell write `./adb.exe` instead of `adb`; on macOS / Linux write `./adb`, or add the tools to PATH.

```shell
adb version
```

## 2. Connect to the receiver

### USB

Use a USB cable that carries data, accept "Allow USB debugging" on the receiver, then run:

```shell
adb devices -l
```

This only works on ports that support USB device debugging. A TV's normal USB-A port usually supports only USB drives. Do not use a USB-A to USB-A cable; prefer network debugging if the TV supports it.

### Network (common for TVs / boxes)

Put the computer and the receiver on the same LAN and turn on network ADB debugging on the receiver. Replace the example IP and port:

```shell
adb connect 192.168.1.100:5555
adb devices -l
```

This works only if the device has that port enabled; not every TV uses `5555`. If the device needs USB to enable TCP mode, authorize it over USB first and follow the [official ADB guide](https://developer.android.com/tools/adb).

If a device with Android 11 or later offers "Wireless debugging / Pair with pairing code":

```shell
adb pair 192.168.1.100:37123
adb connect 192.168.1.100:39817
adb devices -l
```

Enter the pairing code shown on the device. The pairing and connection ports are usually different. Some TVs do not have this feature.

### Check the connection and the target

The device must be listed as `device`:

- `unauthorized`: allow debugging on the device; if there is no prompt, reconnect and check developer options.
- `offline`: reconnect. For network debugging run `adb disconnect IP:port` first.
- Empty list / connection refused: check the cable, driver, IP, actual debugging port, the debugging setting and network isolation.

**Replace `SERIAL` in every command below with the receiver's value from the first column of the list**, such as a USB serial number or `192.168.1.100:5555`. Keep `-s` even with one device, so you do not collect the sender's log by mistake.

## 3. Start recording, then reproduce the problem

Create a folder for the logs on the computer and open the command line there. If ADB is not in PATH, use its full path.

### The problem already happened and cannot be reproduced now

Save the log still on the device, then collect the state in the next section:

```shell
adb -s SERIAL logcat -b all -v threadtime -d > receiver-existing-logcat.txt 2>&1
```

The log buffer is limited and older entries may be gone. Say that this was exported afterwards and give the approximate time.

### The problem can be reproduced (recommended)

1. Keep ADB connected and open Miracast Receiver on the receiver.
2. Optionally clear the old buffer after saving any log you need. **Do not clear it if the problem has happened and you have not exported the log yet**:

   ```shell
   adb -s SERIAL logcat -b all -c
   ```

3. Start recording in the first window:

   ```shell
   adb -s SERIAL logcat -b all -v threadtime > receiver-logcat.txt 2>&1
   ```

   It is normal that the command keeps running without a prompt. The file is saved on the computer, not on the TV.

4. Start casting and reproduce the problem. When it happens, leave everything as it is and export the state in a second window as described below. **Do not leave the app, stop casting, force stop or restart first.**
5. Wait about 10 more seconds and press `Ctrl+C` in the first window. For "the screensaver starts after five minutes without remote input", start recording before casting and cover more than five minutes, without touching the remote or reconnecting.

Do not filter only by PID, tag or error level. Black screens, background start limits, decoder errors, closed activities and screensavers often involve system logs, and the PID can change after a crash or restart.

If `-b all` fails on the device, keep the error and try again without it. A buffer you are not allowed to read is no reason to root the device.

## 4. State at the time of the problem (second window)

Run these in a second window in the log folder, again replacing `SERIAL`. They only read state and do not change settings or permissions:

```shell
adb -s SERIAL shell date > receiver-time.txt
adb -s SERIAL shell getprop ro.product.manufacturer > receiver-device.txt
adb -s SERIAL shell getprop ro.product.model >> receiver-device.txt
adb -s SERIAL shell getprop ro.build.version.release >> receiver-device.txt
adb -s SERIAL shell getprop ro.build.version.sdk >> receiver-device.txt
adb -s SERIAL shell getprop ro.product.cpu.abilist >> receiver-device.txt
adb -s SERIAL shell dumpsys package com.cognizaunce.miracastreceiver > receiver-package.txt
adb -s SERIAL shell dumpsys activity activities > receiver-activities.txt
adb -s SERIAL shell dumpsys activity services com.cognizaunce.miracastreceiver > receiver-services.txt
adb -s SERIAL shell dumpsys window > receiver-window.txt
adb -s SERIAL shell dumpsys power > receiver-power.txt
adb -s SERIAL shell dumpsys media.player > receiver-media-player.txt
adb -s SERIAL shell dumpsys media.audio_flinger > receiver-audio.txt
adb -s SERIAL shell dumpsys SurfaceFlinger --list > receiver-surfaces.txt
```

`receiver-time.txt` holds the device time; say what happened around then. If a command reports "not supported" or "permission denied", keep the message and continue.

For discovery / connection problems, add:

```shell
adb -s SERIAL shell ip addr > receiver-network.txt
adb -s SERIAL shell ip route >> receiver-network.txt
```

**Release builds may not contain the app's own detailed debug logs**, but the system log and the state above are still useful.

## 5. Sender logs, if needed

Send the receiver logs first. Sender logs can help with VLC transcoding, the phone disconnecting, or Cast commands.

For an Android phone, enable and authorize USB debugging, find its serial number with `adb devices -l`, and record in another window:

```shell
adb -s SENDER_SERIAL logcat -b all -v threadtime > sender-logcat.txt 2>&1
```

Replace `SENDER_SERIAL` with the **sending phone's** serial number, start both recordings together and press `Ctrl+C` after reproducing. ADB cannot collect logs from an iPhone / iPad; give the model, iOS / iPadOS version, sending app and version, and the exact steps.

## 6. Attach to an issue

Check that the files are not empty, are from the right device, and contain more than an ADB connection error. Put them in one ZIP and drag it into the issue. Do not paste only a screenshot or a line or two of the error.

Also include:

- What happened, what you expected, repeatable steps, how often it happens, and how long after starting.
- Receiver brand and full model, Android and manufacturer system version, app version and APK architecture.
- Sender model, system version, sending app and version, and the cast method (AirPlay mirroring / video, DLNA, Miracast / Windows `Win+K`, VLC Cast).
- Wi-Fi or cable on each side, same LAN or not, guest network / AP isolation / VPN, and any network change when it disconnected.
- Media source (local, HTTP, SMB, NFS, live), format / codec if known, whether other files work, and whether it plays on the sender.
- The device time of the problem with a screenshot / short video, the last version that worked, and whether only one device or cast method is affected.

Logs can contain media addresses, accounts, access tokens, device identifiers and information about other apps. **Check and mask private data before uploading.** Do not publish media URL query parameters, SMB passwords or private links. Keep timestamps, stack traces, decoder information and surrounding events. A full `adb bugreport` may contain more private data; provide it only if asked and after checking it.

If ADB cannot connect, you can still report the problem: describe the failed steps and messages, and give the device, versions, steps and screenshots.

Afterwards disconnect ADB and turn off USB / network / wireless debugging on the device. Never expose the network debugging port to the internet.

References: [Android ADB guide](https://developer.android.com/tools/adb), [Logcat](https://developer.android.com/tools/logcat).
