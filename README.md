# Mi Remote

An Android Bluetooth HID remote for Xiaomi Google TV, Mi Box, and compatible Bluetooth HID hosts. (Repository and applicationId keep their original names so updates preserve pairing and saved shortcuts.)

The interface uses a charcoal-and-gold layout: compact header with connection status and a settings (⚙) dialog (Wi-Fi TV pairing, Shahid mode, Air Mouse sensitivity), an always-visible TV-apps row, a Touch / Navigation / Air segmented mode switch, a large control surface, one combined media + volume panel, and a bottom capsule bar (Home, Back, Menu, Keyboard).

Features include a touchpad, separate vertical and horizontal scroll strips, navigation keys, long-press OK and Home, motion-based Air Mouse (with a saved sensitivity setting), media controls, relative volume adjustment, and saved-device reconnection.

It can also pair with the TV over **Wireless ADB** (Wireless debugging) to list the TV's launchable apps, show them as shortcuts with their icons, and launch them from the phone.

## Shahid mode (no mouse)

Some apps — notably Shahid (`net.mbc.shahidTV`) — can turn black when this remote is connected. Two likely causes are handled:

1. **HID mouse/pointer presence.** The **Shahid mode (no mouse)** toggle re-registers the Bluetooth HID device with a keyboard + consumer-control descriptor only (no mouse collection), disables the touchpad, Air Mouse, and scroll strips, and switches to the navigation buttons. The choice is saved and applied on startup. Turning it off restores the full mouse + keyboard + consumer descriptor. Switching disconnects and reconnects to the same TV automatically.
2. **Wireless debugging left enabled on the TV** (required for the app shortcuts), which some DRM apps react to. When launching Shahid from the shortcuts, a dialog offers **launch, then turn off wireless debugging**: the app starts Shahid, then runs `settings put global adb_wifi_enabled 0` and `settings put global adb_enabled 0` over ADB (developer options themselves stay on). Shortcuts will not work again until wireless debugging is re-enabled manually on the TV. Other apps are never affected automatically.

Field update: with wireless/USB debugging already off, Shahid stayed black even after disconnecting the remote, and force-stopping Shahid cleared it — after which the remote and mouse worked normally. So the black screen was most likely a stuck Shahid process state rather than a permanent mouse incompatibility. If it recurs: force-stop Shahid first (or restart the TV), then optionally enable Shahid mode before reopening it as a fallback. Shahid mode does not fix an already-black session.

See [README_AR.md](README_AR.md) for Arabic setup instructions, supported behavior, limitations, and GitHub Actions APK build steps.

**Platform notes:** Android 9+ and Bluetooth HID Device API support are required. Actual HID availability depends on the phone manufacturer. Arabic HID text input is not implemented. Horizontal AC Pan is not supported by every Google TV app.
