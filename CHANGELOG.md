# Changelog

All notable changes to HyperDesk. The format follows [Keep a Changelog](https://keepachangelog.com/),
and versions follow [Semantic Versioning](https://semver.org/).

Each `vX.Y.Z` tag publishes a GitHub Release whose notes are the matching section below.

## [Unreleased]

                         ## [0.2.0] - 2026-12-30

### Changed
- **Switched window helper from Wireless debugging to Shizuku**: HyperDesk now runs its privileged shell helper
  through Shizuku's `UserService` daemon (`IShellService` AIDL) instead of an embedded ADB client
  (`libadb-android`). No Wi-Fi connection, network permissions, or on-device Wireless debugging pairing is
  required anymore.
- Raised `minSdk` to 36 (Android 16 / HyperOS 3+4).

### Added
- **Master On/Off switch & Quick Settings tile**: Turn HyperDesk off from the top of Settings or the Android
  Quick Settings shade to temporarily disable desktop mode and mirror your phone normally to a TV or Chromecast.
- **Protected apps (`FLAG_SECURE`) handling**:
  - On Android 17's bridged virtual display, HyperDesk now requests `VIRTUAL_DISPLAY_FLAG_SECURE` automatically
    when Shizuku runs with root privileges so banking apps and password managers can render on the monitor,
    falling back cleanly on non-root setups.
  - Added **"Always open on phone"** in taskbar and window title-bar menus (and manageable in Settings) so
    protected apps automatically open on the phone screen (waking the phone panel if it was turned off).
- **Audio output switching** in Settings and Quick Settings, with automatic USB audio preference while docked.
- **External keyboard layout switching** per keyboard, plus a default layout for newly connected keyboards.
- **Mouse sensitivity & acceleration** settings.
- **Suppress phone vibrations** while docked, and drag-and-drop reordering of pinned taskbar icons.
- **Three-finger drag** and brief **drag-lock** repositioning on the phone touchpad, with a visual drag indicator.

### Fixed
- **Phone touchpad dragging & tracking**: Reworked `TouchpadActivity` and `ShellServer.Pointer` so single-finger
  movement no longer collides with tap detection, double-tap-and-drag delays Tap 1 so dragging a window title bar
  no longer triggers double-click maximize, holding the Left button coordinates cleanly with pad touches, and
  `uinput` automatically recovers if the helper reconnects or restarts.
- **USB webcam + USB audio interface hub conflict**: Classified USB video devices (`USB_CLASS_VIDEO`) so webcams
  never steal media audio routing, added USB attach monitoring, and implemented ALSA + `IAudioService` recovery
  (automatic while docked, plus a manual **Reconnect USB audio** button in Settings) to restore USB audio
  interfaces evicted by a webcam sharing the same hub.
- Fixed start menu button toggling, window drag handles on desktop and title bars, wallpaper settings, phone
  screen off behavior, and cursor latency.

## [0.1.1] - 2026-11-25

### Added
- HyperOS 4 / Android 17 support. Android 17 keeps a connected monitor in mirroring mode, where apps cannot open;
  HyperDesk now runs the desktop on a display of its own and shows it full-screen on the monitor. The mouse and
  keyboard follow automatically.

### Fixed
- Brief glitches on both screens: HyperDesk re-applied the layout of its resize handles every 2.5 seconds even when
  nothing had moved, which made HyperOS re-check the displays and reset the phone's refresh rate each time.
- After a system update forgets HyperDesk's Wireless debugging pairing, HyperDesk now says so and offers to pair
  again, instead of showing an SSL error.

## [0.1.0] - 2026-11-11

First public release. Tested on a Xiaomi 15 Ultra (HyperOS 3.0, Android 16); see ROADMAP.md for which features
have been verified on a device.

### Added
- Desktop on an external monitor: apps open as real, resizable desktop windows instead of Xiaomi's phone-shaped
  floating windows, with title bars, shadows and a wallpaper.
- Window management: drag by the title bar, resize from the edges, double-click to maximize, snap to halves and
  quarters by dragging to an edge or corner, and a window menu (right-click the title bar) with halves, thirds,
  two-thirds, full screen and "New window".
- Exclusive full screen for games and remote-desktop apps (Meta+F or F11).
- Taskbar with pinned and running apps, window previews on hover, tooltips, and middle-click to close.
- Start menu with search across apps, phone settings, sums and the web.
- Quick settings: Wi-Fi, Bluetooth, volume, media controls, phone screen, screenshot, and notifications.
- The phone's notifications on the monitor.
- Keyboard shortcuts: Alt+Tab with previews, Meta for the start menu, Meta+arrows, Meta+1…9, Meta+D, Meta+A,
  Meta+Shift+S and Alt+F4.
- Phone as touchpad and keyboard when no mouse is attached.
- Interface size for the monitor (85–150%), four wallpapers or your own photo, seven accent colours, and a
  centred or left-aligned taskbar.
- Optional do-not-disturb and phone screen off while docked.
- Setup guide that sets everything up on the phone alone, through Android's Wireless debugging: no computer and
  no root. The pairing code can be typed straight into a notification.
- The mouse pointer stays on the monitor while it is connected.

[Unreleased]: https://github.com/3ig/hyperdesk/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/3ig/hyperdesk/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/3ig/hyperdesk/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/3ig/hyperdesk/releases/tag/v0.1.0
