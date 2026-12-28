# Firmware import

Each workflow has its own workspace (`workspaces/usb|wifi|bluetooth`). The picked ZIP is copied
there unchanged, inspected, then extracted.

## Always rejected
Unreadable or corrupt ZIPs, CRC failures, `..` or absolute paths, over 100 MB or 3000 files,
several separate projects in one ZIP, unsupported platforms or boards.

## Source projects
| Type | Recognised by | Target comes from |
|---|---|---|
| PlatformIO | `platformio.ini` | `board` |
| ESP-IDF | `CMakeLists.txt` with `project()` and `main/` | `sdkconfig[.defaults]` |
| Arduino | `.ino` | default board in Settings |

## Compiled packages
In order of preference: `pe32c.json`, ESP-IDF `flasher_args.json`, ESP Web Tools `manifest.json`,
`bootloader.bin` + `partitions.bin` + `firmware.bin` (+ `boot_app0.bin`), or one `*merged.bin` / `*factory.bin`.

    {"chip":"esp32","parts":[{"offset":4096,"path":"bootloader.bin"},
      {"offset":32768,"path":"partitions.bin"},{"offset":65536,"path":"app.bin"}]}

Checked: image magic, chip ID, checksum, SHA-256, partition MD5 and overlaps, alignment, flash size.

## Purpose check
| Workflow | Needs |
|---|---|
| USB OTG | any valid ESP32 firmware |
| Wi-Fi | a Wi-Fi header **and** a call that uses it |
| Bluetooth | a BLE or Classic header **and** a call that uses it |

Comments, string literals and file names do not count. A binary-only package for Wi-Fi or
Bluetooth must contain the PE32C update library, which is how its purpose is verified.
This is a heuristic on source text, not a security scan: it can miss unusual coding styles
and cannot prove what firmware does.

## Keeping wireless updates working
Include `PE32C_OTA_WiFi.h` or `PE32C_OTA_BLE.h` (from `firmware/`) in your firmware and call
`begin()` and `handle()`. Otherwise the app warns that the next update needs USB.
Projects using only ArduinoOTA or their own updater are not recognised as update services.

## What "Completed" means
- USB: the chip's MD5 of every written region matches the files.
- Wi-Fi / BLE: after restart the board reports the SHA-256 of the new image as running.
- "Sent, not confirmed": the board accepted the image but did not report back.
