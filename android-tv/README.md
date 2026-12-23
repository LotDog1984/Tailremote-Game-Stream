# Tailremote Game Stream for Android (TV and phone)

A small Android app that opens a Tailremote Game Stream PC full screen and
forwards game controllers (Bluetooth or USB) to the PC, where they appear as
Xbox 360 controllers. The same APK works on Google TV / Android TV (D-pad
layout) and on Android phones and tablets (touch layout, the phone's own
screen resolution, follows rotation). Both find PCs on the home network.

iPhone and iPad: there is no app (Apple only allows apps through the App
Store); open the address in Safari or Chrome instead, and type it, since a
browser cannot search the network.

## Install

1. Download `TailremoteGameStream-android.apk` from the
   [latest release](https://github.com/LotDog1984/Tailremote-Game-Stream/releases/latest) (direct link for the Downloader app:
   `https://github.com/LotDog1984/Tailremote-Game-Stream/releases/download/latest/TailremoteGameStream-android.apk`), or build it yourself:
   `gradle -p android-tv assembleRelease` with JDK 17 and the Android SDK.
2. **On a phone:** open the direct link above in Chrome, tap the downloaded
   file, and allow Chrome to install unknown apps when Android asks. Done;
   skip the TV steps below.
3. On the TV: Settings → System → About → click **Android TV OS build** seven
   times to enable Developer options, then turn on **USB debugging** /
   **Network debugging**.
4. From a computer on the same network:
   `adb connect <tv-ip>:5555` then `adb install TailremoteGameStream-android.apk`.
   (Alternatively, use a sideloading app such as "Send files to TV" or
   "Downloader".)

It installs next to the original TailRemote TV app (its own app id,
`com.tailremote.gamestream.tv`). If you installed a Game Stream TV build from
before 3.0.8, uninstall that one once.

## Updates

On launch, and with **Check for updates** on the connection screen, the app
checks the repository's latest release. If a newer build is
out it asks first; on **Install** it downloads the APK over HTTPS, checks its
SHA-256, and hands it to Android, which asks you to confirm. The first time,
Android asks you to allow this app to install unknown apps.

Release APKs are signed with the key in `keystore/` (a public test key) unless
the repository secrets `TV_KEYSTORE_BASE64`, `TV_KEYSTORE_PASSWORD`,
`TV_KEY_ALIAS` and `TV_KEY_PASSWORD` are set. Updates only install over an app
signed with the same key, so if you switch keys, uninstall the app once.

## Use

Everything works with the TV remote (D-pad, OK, Back); no mouse or keyboard
is needed.

- **Connect.** Each PC has two buttons, **Local Network** and **Tailscale**. A
  green light means the PC can be reached that way right now; highlight one and
  press OK. The app finds PCs on the home network by itself (the PC needs LAN
  mode or Tailscale turned on) and remembers them.
  - Tailscale needs the Tailscale app on the TV, signed in to the same account
    as the PC.
  - Local Network asks for the PC's passcode once.
  - For a PC the app has never seen at home, choose **PC not listed?** and type
    the address from **Games & settings → Connect** on the PC once.
- **Pick an app.** If apps are set up on the PC (Games & settings on the PC), the app
  list opens: Desktop first, then your games. Move with the D-pad (or a
  controller's D-pad / stick), press OK (or A). When the game closes, you are
  back on the list.
- **During a stream** the remote's D-pad and OK reach the PC as arrow keys and
  Enter. Press **Back** for the TailRemote menu: Resume, Apps, Stream settings
  (codec, frame rate, bitrate, HDR, Game mode), Disconnect, Change PC. On a
  controller, press **Select + Start** (View + Menu) together for the same
  menu. Back again closes the menu.
- On the app list, choose **Back to connections** at the top (or press Back twice) to
  return to the connection screen.
- Pair controllers with the TV as usual. Up to four are forwarded, with rumble.
- Xbox-style controllers on a cable or USB dongle: Android asks whether the app may
  use the controller. Press **Allow** and the app reads it directly, which gives
  vibration (Android itself offers none for most of them) and the least input delay.
  Without it the controller still works, but does not vibrate.

## Notes

- Video decoding uses the TV's WebView. Most Google TV devices decode H.264 in
  hardware; HEVC depends on the device. Leave the codec on Automatic.
- Controllers are read natively (the WebView's Gamepad API is not reliable),
  then passed to the page through `window.TailRemoteAndroid`.
- On a phone, touch works as in the phone browser viewer, with the toolbar
  for the keyboard and stream settings. A paired controller works as on the
  TV.

## How the TV plays video

On a TV the app plays the stream itself: WebRTC (libwebrtc) hands each frame to
the TV's hardware decoder, which draws straight onto the screen, and the web
page with the menus stays transparent on top. The stream settings show
"TV Decoder" when this is in use. Phones and tablets keep the web player, which
supports pinch to zoom.
