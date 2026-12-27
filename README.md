# PhoneESP32 0.1

Status: see the Actions tab for the latest APK build. The app has not yet been tested on a device.

## Included
- GPIO 0-39 simulator (INPUT/OUTPUT, HIGH/LOW, PWM; 34-39 input only)
- Sensor readings with a live graph
- ZIP / single-file import through Android's file picker
- Project tree, new/rename/delete
- Editor with C/C++ highlighting, find, replace all
- platformio.ini viewer and a keyword-based RF safety check

## Not built yet
Wi-Fi tools and web server, Bluetooth, GPS, scripting, IoT dashboard, data logging, settings,
code completion, error highlighting, file tabs, dependency checking, folder import,
firmware compilation, firmware export, USB flashing.

## Install
1. Open the Actions tab and the latest successful "Build APK" run.
2. Download the `PhoneESP32-apks` artifact and unzip it.
3. Open `app-release.apk` (or `app-debug.apk`) and allow installing from that source.

The release APK is signed with a debug key, which changes between CI runs, so uninstall
the old version before installing a new one (this deletes imported projects).
