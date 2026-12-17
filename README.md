# Mi Remote

An Android remote for Xiaomi Google TV and Mi Box that turns the phone into a full remote with an air-mouse pointer, two-way screen sharing, and two-way file transfer. It consists of two apps: **Mi Remote** on the phone and **Mi Remote Companion** on the TV; the companion is installed and configured automatically from the phone app. See [README_AR.md](README_AR.md) for the full Arabic guide.

## Connection

- **Bluetooth is the primary persistent connection**: paired once with the TV, saved, and reconnected automatically on app open — never requested at every press. Buttons, pointer, air mouse, and scrolling run over it.
- **One automatic connection on open**: the app discovers the companion on the local network by IP (remembering the last successful address and updating it if it changes), connects silently, and shows a ready status — no button press, no data entry.
- **Wireless debugging is a one-time setup** behind the same one-connection button, used to install/configure the companion and enable favorites; its pairing is saved and reconnects silently, with no separate connection prompts in the UI, settings, or feature presses.
- **The companion is the hub** between the TV and the remote: a persistent two-way link with heartbeat, ACK/resend, auto-reconnect, live TV system status, a copyable diagnostic log, and background-app/cache maintenance.

## Control

- Power, Assistant, OK, Back, Home, Apps, and volume buttons in a charcoal-and-gold layout.
- Three modes, with the last one remembered on reopen: **Touch** (touchpad plus gold-lines-only scroll strips), **Navigation** (direction keys), and **Air** (motion pointer, tap the surface to click, fixed sensitivity).
- Clicks land on what is under the cursor; scrolling is real finger-following page scrolling, with Bluetooth HID scrolling preserved when the companion is unavailable.
- **Favorites**: TV apps in an always-visible row, one tap opens the app on the TV; add, delete, and drag-reorder by handle, saved immediately.
- **Volume** in the TV's actual degrees, one degree per press shown instantly, with mute and a temporary slider on long-press.
- **Live typing** in Arabic and English: each character appears instantly on the TV; backspace deletes one character instantly and repeats on long-press.
- **Google Assistant voice**: long-press the Assistant button and speak into the phone microphone; the TV Assistant hears and executes.

## Sharing, files, and media

From the **Share Screen / TV Mirror** button:

- **TV to phone**: mirror the TV screen on the phone (sequential frames) with **direct touch on the mirror** — tap to select what is under the finger, drag to scroll.
- **Phone to TV**: mirror the phone screen on the TV (sequential frames).
- **Transfer files to the TV**: pick one or more files on the phone and send them directly over the local network to `Download/Mi Remote` on the TV, with progress, overwrite confirmation on duplicate names, and success notices on both sides.
- **Receive files from the TV**: list files in `Download` and `Download/Mi Remote` on the TV with sizes, and pull the chosen ones to `Download/Mi Remote` on the phone with progress, overwrite confirmation, and a success message.
- **Share from other apps**: Share → Mi Remote from any app sends the file(s) straight to the TV.
- **Cast media**: play a phone video, image, or audio file on the TV directly over the local network without copying it, with video seeking and a stop button.
- **Phone camera on the TV**: live camera stream to the TV (sequential frames) with a stop button.
- **Phone microphone on the TV**: phone audio plays through the TV speakers live, with a stop button.

File and media transfer run over the local network with no wireless debugging per transfer; wireless debugging is only for first setup.

## Permissions

On first run after install the app asks directly for its permissions, with no explanation screens: Bluetooth, microphone, camera, and notifications. Files and media need no permission (system picker, saved to `Download/Mi Remote`). Permission states are visible in settings with a "request missing permissions" button and a button to the app permission settings.

## Install and use

1. Install `app-debug.apk` on the phone, open it, and grant the requested permissions.
2. On the TV, enable **Wireless debugging** in developer options; phone and TV on the same Wi-Fi.
3. Press the one-connection button once and enter the pairing code shown on the TV; the companion is installed and configured on the TV automatically, and may ask once to enable the "Mi Remote Companion" accessibility service on the TV.
4. Pair Bluetooth with the TV once when asked.
5. After that, the app connects automatically on every open and all services work from one interface.

## Build

GitHub Actions builds the phone app and the companion together on every push, in an artifact named `Xiaomi-Air-Remote-Android-Builds` containing `app-debug.apk` and `companion-debug.apk`. The phone needs Android 9+ with Bluetooth HID Device support, which depends on the phone manufacturer.
