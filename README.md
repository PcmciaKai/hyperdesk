# HyperDesk

A desktop for an external monitor on Xiaomi phones running HyperOS, powered by Shizuku.

Xiaomi dropped PC mode from its phones and HyperOS keeps Android's own desktop mode switched off. HyperDesk turns
it back on and builds a desktop around it: real resizable windows, a taskbar, a start menu and keyboard
shortcuts. Plug the phone into a USB-C dock or monitor and the desktop appears there; the phone keeps working as a
phone, or becomes the touchpad and keyboard.

> **Early release.** Developed and tested on one phone (Xiaomi 15 Ultra, on HyperOS 3.0 / Android 16 and
> HyperOS 4.0 / Android 17) with a USB-C dock and an ultrawide monitor. Some features are built but not yet verified on a device; [ROADMAP.md](ROADMAP.md)
> says which. HyperDesk is not affiliated with Xiaomi.

## Features

- **Windows**: every app on the monitor is a real desktop window at its true size, with a title bar, shadow and
  border. Drag by the title bar, resize from the edges, double-click to maximize, drag to an edge or corner to
  snap. Right-click a title bar for halves, thirds and two-thirds layouts, full screen, "Always open on phone", or
  a new window.
- **Exclusive full screen** for games and remote-desktop apps (Meta+F or F11).
- **Taskbar** with pinned and running apps (drag to reorder), window previews on hover, clock and battery.
- **Start menu** with search across apps, phone settings, sums and the web.
- **Quick settings**: Wi-Fi, Bluetooth, audio output switcher, volume, media controls, phone screen, screenshot,
  and your notifications.
- **Notifications** from the phone appear on the monitor.
- **Keyboard shortcuts**: Alt+Tab with previews, Meta for the start menu, Meta+arrows to snap, Meta+1…9 for
  taskbar apps, Alt+F4 to close.
- **Phone as touchpad and keyboard** when no mouse is attached (tap to click, double-tap & drag with drag-lock,
  three-finger drag, two-finger scroll and right-click).
- **On/Off switch & Quick Settings tile** so you can pause HyperDesk whenever you want normal TV / Chromecast
  mirroring.
- **External peripherals**: mouse sensitivity & acceleration, per-keyboard layout switching, and USB audio
  interface routing with automatic webcam hub conflict recovery.
- **Interface size** for the monitor (85–150%), wallpapers (or your own photo) and accent colours.
- **Works offline via Shizuku**: no Wi-Fi connection or computer is needed once Shizuku is running.

## Requirements

- A Xiaomi phone on HyperOS 3 (Android 16) or HyperOS 4 (Android 17) that outputs video over USB-C
  (DisplayPort Alt Mode). Flagships do; most Redmi and POCO phones do not.
- A monitor, connected directly by USB-C or through a dock.
- [Shizuku](https://shizuku.rikka.app/) installed and running (started via Wireless debugging, ADB, or root).
  HyperDesk itself does not need Wi-Fi or any network permissions.
- On Xiaomi phones, **USB debugging (Security settings)** in Developer options, which needs a Mi account. The
  setup guide only asks for it if the phone refuses HyperDesk's permission.

Other HyperOS versions and other Android phones may work but are untested.

## Install

1. Install and start [Shizuku](https://shizuku.rikka.app/) on your phone.
2. Download the latest `hyperdesk-X.Y.Z.apk` from [Releases](../../releases) on the phone and open it.
   Allow installs from your browser or file manager when Android asks.
3. Open **HyperDesk** and follow the setup guide:
   1. Tap **Authorize HyperDesk** when Shizuku asks for permission.
   2. HyperDesk grants its settings permission, switches on desktop mode and its taskbar service, and binds its
      window helper automatically.
4. Connect the monitor.

To keep HyperDesk from being closed by HyperOS, lock it in the recent-apps screen and set its battery use to
**No restrictions** (the last step of the guide has a button for this).

## What HyperDesk changes on your phone

HyperDesk works by switching documented Android and HyperOS settings through Shizuku. It does not modify system
files.

| Change | When | Undone |
| --- | --- | --- |
| Developer options: *Force desktop mode*, *Enable freeform windows*, *Force activities to be resizable* | Setup (toggled off when HyperDesk master switch is Off) | Turn off HyperDesk or switch them off in Developer options |
| HyperDesk's accessibility service (draws the desktop, tracks windows, handles shortcuts) | Setup | Settings → Accessibility, or uninstall |
| Notification access (to show notifications on the monitor) | Setup | Settings → Notification access, or uninstall |
| Battery optimisation exemption | Setup | Uninstall |
| Xiaomi's window "dots" (`disable_decoration_dot`) turned off | While a monitor is connected | On disconnect |
| Android's on-screen keyboard kept off the monitor | While a monitor is connected | On disconnect |
| Monitor density (Interface size) | When you change it | Set Interface size to 100% |
| Gesture navigation with the gesture line hidden | Only while a window is in full screen | On leaving full screen |
| Do not disturb / vibration suppression / USB audio route | Only if enabled while docked | On disconnect |

The accessibility service does not read or store what is on screen. HyperDesk has no internet permission, no
analytics, and sends nothing anywhere.

## Shortcuts

| Keys | Action |
| --- | --- |
| Meta | Start menu |
| Alt+Tab | Switch windows |
| Meta+← / → | Snap left / right |
| Meta+↑ / ↓ | Maximize or restore / minimize |
| Meta+F or F11 | Full screen |
| Meta+D | Show the desktop |
| Meta+A | Quick settings |
| Meta+1 … 9 | Taskbar apps |
| Meta+Shift+S | Screenshot of the monitor |
| Alt+F4 | Close the window |

## Troubleshooting

- **The desktop disappeared from the monitor**: open HyperDesk. If HyperOS closed it, the app restarts its
  service, and the settings screen shows what is not running.
- **Windows cannot be moved after restarting the phone**: open Shizuku and start its service; HyperDesk
  reconnects automatically without needing Wi-Fi.
- **"The phone refused the permission"**: switch on *USB debugging (Security settings)* in Developer options, then
  tap *Try again*.
- **Banking apps or Bitwarden appear black on Android 17**: Android blocks `FLAG_SECURE` content on non-root
  virtual displays. Right-click the app in the taskbar or title bar and choose **Always open on phone**, enable
  *Allow screen capture* inside Bitwarden, or run Shizuku with root privileges (which lets HyperDesk create a
  secure virtual display automatically).
- **Mirroring to a TV / Chromecast opens desktop mode**: toggle HyperDesk **Off** at the top of Settings or from
  its Quick Settings tile.
- **Installing a release over a build you made yourself fails**: the two are signed with different keys. Uninstall
  HyperDesk first.

## How it works

- `DeskService` (an accessibility service) draws the taskbar, menus and window frames as overlays on the monitor
  and follows which windows are open.
- `ShellUserService` / `ShellServer` runs as a privileged Shizuku `UserService` daemon (`IShellService.aidl`) with
  shell (UID 2000) or root (UID 0) rights. It moves, resizes, raises and closes windows, manages mouse/keyboard/USB
  audio routing, and provides the `uinput` virtual mouse for the touchpad.
- On Android 17, which keeps a monitor in mirroring mode where apps may not open, the helper creates a desktop
  display of HyperDesk's own (with `VIRTUAL_DISPLAY_FLAG_SECURE` when running as root) and `Bridge` shows it
  full-screen on the monitor. The desk, mouse and keyboard all run on that display.

## Build

Needs JDK 17 and the Android SDK.

```bash
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
scripts/build.sh                 # build, install on a connected phone and restart the helper
```

Development scripts in `scripts/` (all use `adb`):

| Script | Purpose |
| --- | --- |
| `build.sh` | Build, install and restart the helper |
| `start-helper.sh` / `stop.sh` | Start the helper from a computer / turn HyperDesk off |
| `hd` | Send one request to the helper, e.g. `scripts/hd tasks -1` |
| `dbg` | Trigger keyboard- and mouse-only features, e.g. `scripts/dbg switch` |
| `probe.sh` | Read-only dump of the phone's desktop-mode state |
| `desktop-mode.sh` | Switch the desktop-mode flags by hand |

Releases are built and signed by GitHub Actions from version tags; see [docs/RELEASE.md](docs/RELEASE.md).

## Credits

- [Shizuku](https://github.com/RikkaApps/Shizuku) by RikkaApps, for running the privileged helper service cleanly
  without Wireless debugging or Wi-Fi inside HyperDesk.
- [HyperDesktopUnlock](https://github.com/the-marox/HyperDesktopUnlock), an LSPosed module for HyperOS 4 that showed
  where Xiaomi switches desktop mode off.
