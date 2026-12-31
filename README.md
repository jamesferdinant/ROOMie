# ROOMie — Ambient Lighting & Screen Sync

**Developed by James Ferdinant** · [GitHub](https://github.com/jamesferdinant)

ROOMie combines an Android lighting controller, ESP32 firmware and a Windows desktop screen-sync application. Synchronize LED strips with the colors at the edges of the screen, design strip layouts, and control room lighting over Wi-Fi or Bluetooth.

## Project components

- **Android:** Kotlin and Jetpack Compose, lighting presets, room layout editor, and Bluetooth / TCP transport (`app/`).
- **ESP32:** firmware **v5.2.0** (`firmware_final/firmware_final.ino`). Earlier firmware sketches are retained for reference.
- **Windows:** Python screen color sampling, strip mapping and local UDP lighting streaming (`pc/`).
- **Tools:** command-line controller and mock light for development (`tools/` and `pc/`).

## Downloads

[Download the Android APK and Windows EXE from GitHub Releases](https://github.com/jamesferdinant/ROOMie/releases).

The Android preview is debug-signed (Android 8 or newer); the Windows preview is an unsigned 64-bit executable. Use the checksum file to verify downloads. These preview builds have not been tested end-to-end with physical lighting hardware.

## Getting started

Review the Android Gradle project, the ESP32 sketch, and the desktop dependencies in `pc/requirements.txt`. Use your own lighting controller configuration. The Bluetooth CLI example requires replacing its placeholder address with your own paired device address.

Desktop screen-sync is started and stopped by the user. It captures screen colors for local lighting control; use only on a screen you are authorized to capture. The public copy keeps the Windows capture indicator enabled by default. Wi-Fi configuration is intended for your own trusted local network.

## Release status

This is a public portfolio source snapshot of ROOMie. Device-specific Bluetooth address, generated firmware binaries, local configuration, and artwork not cleared for release are not included. The Android launcher uses the included vector resources. Preview builds are provided separately. No hardware tests or production release certification are claimed. Existing third-party rights and notices remain applicable. No new license is granted by making this source visible.

## Contributions

Please read [CONTRIBUTING.md](CONTRIBUTING.md) and request the maintainer's approval before preparing a contribution.
