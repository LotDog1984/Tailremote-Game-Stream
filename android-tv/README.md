# TailRemote TV (Google TV / Android TV client)

A small Android app that opens a TailRemote host full screen on a TV and
forwards game controllers paired to the TV (Bluetooth or USB) to the host,
where they appear as Xbox 360 controllers.

## Install

1. Get `app-debug.apk` from the **Build Android TV app** workflow run in
   GitHub Actions (artifact `TailRemoteTV-debug-apk`), or build it yourself:
   `gradle -p android-tv assembleDebug` with JDK 17 and the Android SDK.
2. On the TV: Settings → System → About → click **Android TV OS build** seven
   times to enable Developer options, then turn on **USB debugging** /
   **Network debugging**.
3. From a computer on the same network:
   `adb connect <tv-ip>:5555` then `adb install app-debug.apk`.
   (Alternatively, use a sideloading app such as "Send files to TV" or
   "Downloader".)

## Use

- First launch asks for the PC's address:
  - Tailscale: `https://<pc-name>.<tailnet>.ts.net:7443` (the TV must be signed
    in to Tailscale; the Tailscale Android TV app works on Google TV).
  - LAN / VPN mode: the `http://<pc-ip>:7444/t/<code>` link shown in TailRemote
    on the PC.
- Pair controllers with the TV as usual. Up to four are forwarded, with rumble.
- Press **Back** twice on the remote to change the PC address.

## Notes

- Video decoding uses the TV's WebView. Most Google TV devices decode H.264 in
  hardware; HEVC depends on the device. Leave the codec on Automatic.
- Controllers are read natively (the WebView's Gamepad API is not reliable),
  then passed to the page through `window.TailRemoteAndroid`.
