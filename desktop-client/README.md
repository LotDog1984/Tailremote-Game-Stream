# Tailremote Game Stream for Mac and Linux

The desktop client for Tailremote Game Stream. It opens the stream from your
Windows gaming PC in its own window, full screen if you like, with
controllers, the game mouse (pointer lock) and keyboard capture.

## Download

From the [latest release](https://github.com/LotDog1984/Tailremote-Game-Stream/releases/latest):

| Computer | File |
| --- | --- |
| Mac with Apple Silicon (M1 or later) | `TailremoteGameStream-mac-arm64.dmg` |
| Mac with Intel | `TailremoteGameStream-mac-x64.dmg` |
| Linux (most distributions) | `TailremoteGameStream-linux-x86_64.AppImage` |
| Debian / Ubuntu | `TailremoteGameStream-linux-amd64.deb` |

### First start on a Mac

The app is not signed with an Apple Developer ID, so macOS blocks it the
first time:

1. Open the `.dmg` and drag **Tailremote Game Stream** to **Applications**.
2. Open it from Applications. macOS says it can't check the app; click **Done**.
3. Open **System Settings → Privacy & Security**, scroll down, and click
   **Open Anyway** next to Tailremote Game Stream. Confirm with your password.
4. When macOS asks to find devices on your local network, click **Allow**, so
   the app can find your PC.

If macOS says the app is "damaged", run this once in Terminal, then open it
again: `xattr -dr com.apple.quarantine "/Applications/Tailremote Game Stream.app"`

### Linux

AppImage: `chmod +x TailremoteGameStream-linux-x86_64.AppImage`, then run it.
Some distributions need `libfuse2` for AppImages. The `.deb` installs with
`sudo apt install ./TailremoteGameStream-linux-amd64.deb`.

## Use

- **Connect.** Each PC has two buttons, **Local Network** and **Tailscale**. A
  green light means the PC can be reached that way right now. The app finds PCs
  on your network by itself (turn on LAN mode or Tailscale in Tailremote Game
  Stream on the PC) and remembers them, so Tailscale also works away from home.
  For a PC it has never seen at home, open **PC not listed?** and type the
  address from **Games & settings → Connect** on the PC once.
- **Play.** The toolbar has the app list and the stream settings: codec,
  HDR, frame rate, bitrate and resolution. Full screen with the toolbar button
  or the View menu; in full screen the keyboard goes to the PC, and in games
  the game mouse locks the pointer.
- **Change PC:** the **Back to connections** button on the app list, or Connection → Change PC (⌘⇧H on a Mac, Ctrl+Shift+H on Linux).

The streaming page comes from the PC itself, so the app always matches the
host's features.

## Updates

The app checks the latest release when it starts, and from **Check for
Updates…** in the menu. It asks before downloading; the download is HTTPS
only, checked against its SHA-256 in `latest.json`, and the app then replaces
itself and restarts (Mac app in a writable folder such as Applications, or an
AppImage). A `.deb` install opens the release page instead.

## Build

```sh
cd desktop-client
npm ci
npm test
npm start                 # run from source
npm run dist:mac          # on a Mac: .dmg and .zip for arm64 and x64
npm run dist:linux        # AppImage and .deb
```
