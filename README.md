# SSD Eject (Android — No Root)

<p align="center">
  <img src="SSD_EJECT_ICON.png" width="128" alt="SSD Eject Icon" />
</p>

A lightweight, **no-root** Android utility that cleanly shuts down external USB-C NVMe SSD enclosures (specifically tested with **SHARGE Disk Pro 2 Ultra** + **Realtek RTL9210C** + **Lexar NM790 2TB** on **Google Pixel 10 Pro**) to prevent NVMe `Unsafe Shutdown` and USB-C reconnect loops.

---

## Why This Exists

When using a multi-function NVMe enclosure like the **SHARGE Disk Pro 2 Ultra** (`VL822` + `VL605` + `RTL9210C`) directly on a **Google Pixel 10 Pro** without external power:

1. Android's built-in **Eject** cleanly unmounts the `exFAT` filesystem, **but does not send a hardware stop command** (`SCSI START STOP UNIT`) to the `RTL9210C` bridge.
2. Unplugging the cable cuts power to an active NVMe SSD, incrementing SMART **`0D` (`Unsafe Shutdowns`)**.
3. On the next connection, the NVMe controller runs **Power-Loss Recovery**, causing a brief startup current spike that exceeds the Pixel's USB-C VBUS limit (when combined with the Disk Pro 2 hub) → **continuous connect/disconnect loop** until revived on a Mac/PC or with external PD power.

---

## How `SSD Eject` Fixes It

Using Android's standard **USB Host API (`UsbManager`)** — **no root, no internet permission**:

1. After Android's normal **Eject** closes `exFAT`, **SSD Eject** automatically (or on tap) claims the `RTL9210C` USB Mass Storage Bulk-Only Transport (`BOT`) interface (`class 0x08`, `subclass 0x06`, `protocol 0x50`).
2. Sends **`SCSI SYNCHRONIZE CACHE (10)`** (`0x35`) → NVMe Flush.
3. Sends **`SCSI START STOP UNIT`** (`0x1B`, `LOEJ=1, START=0`, identical to macOS `diskutil eject`) → clean NVMe shutdown (**+0 Unsafe Shutdowns**).
4. **Holds the USB interface locked** until you physically unplug the cable, preventing Android's kernel `uas` driver from waking and remounting the SSD.

---

## Download & Usage

1. Download **`releases/SSD_EJECT.apk`** and install it on your Android device.
2. Finish recording/transferring files (e.g., in Blackmagic Camera).
3. Tap Android's standard **Eject** in the notification shade (or Storage Settings).
4. **SSD Eject** automatically stops and locks the NVMe drive (or tap **«Усипити SSD»** in the app / notification).
5. Once it shows **`✅ SSD спить — можна витягати`**, unplug the cable.

---

## Tested Hardware

- **Phone:** Google Pixel 10 Pro (stock Android, no root)
- **Enclosure:** SHARGE Disk Pro 2 Ultra (`VL822` `0xc2e4`, `VL605` `02.00.04.00`, `RTL9210C` `0x2237`)
- **SSD:** Lexar NM790 2TB NVMe (exFAT)

## Permissions

- `android.hardware.usb.host` — talk directly to the USB-to-NVMe bridge via `UsbManager`
- `VIBRATE` — short haptic feedback when the SSD is safely stopped
- `POST_NOTIFICATIONS` — minimalist status indicator in the notification shade (auto-clears on unplug)
- **No internet access. No storage access. No analytics.**
