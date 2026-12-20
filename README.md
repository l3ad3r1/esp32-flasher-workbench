# ESP32 Flasher Workbench

Android app for USB flashing, serial monitoring and firmware inspection of ESP boards. This workbench extends [ESP Flasher by Jaroslav Burian](https://github.com/Dzarda7/esp-flasher-android).

## Build

Install JDK 17 or newer, Android SDK 37, the Android NDK and CMake versions specified in the project. Clone with submodules.

```sh
git clone --recursive https://github.com/l3ad3r1/esp32-flasher-workbench.git
cd esp32-flasher-workbench
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

On Windows use `gradlew.bat`. The debug APK is in `app/build/outputs/apk/debug/`.

## Firmware library

See [catalog](FIRMWARE-CATALOG.md), [safety](FIRMWARE-SAFETY.md) and [provenance](THIRD-PARTY-CATALOG.md). Check the exact board and flash layout before writing. USB flashing requires an Android device with USB host support. The C3 Wi-Fi OTA example is in `examples/C3OtaReceiver`.

## Credits and licenses

- [ESP Flasher](https://github.com/Dzarda7/esp-flasher-android) by Jaroslav Burian, MIT. Original copyright and license are retained in [LICENSE](LICENSE).
- [Espressif esp-serial-flasher](https://github.com/espressif/esp-serial-flasher), Apache-2.0, included as a pinned submodule.
- [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android), MIT.
- Firmware catalog projects retain their respective licenses and attribution.

## Community firmware

Browse the Community section in the firmware library. Submit a release or follow the build guide at [ESP32 Community Firmware](https://github.com/l3ad3r1/esp32-community-firmware). Listings require a signed release after maintainer review. The app verifies the signature, rejects expired or older releases, caches the last valid catalog for up to 90 days from signing, and checks the downloaded application and partition hashes. Refresh before use to pick up withdrawals. Hardware compatibility still requires testing.

## Build variants

Run ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDeviceTest for local checks with JDK 21. The deviceTest APK disables debugging but uses the local debug signing key for in-place development upgrades. Keep that key local. For distribution use assembleRelease with ANDROID_KEYSTORE, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS and ANDROID_KEY_PASSWORD set via a secure environment. Without them release output is unsigned.


The distribution application ID ends in .workbench to coexist with upstream ESP Flasher. Development installations retain the original ID. Export needed backups before changing packages. Backups can contain credentials. They are excluded from automatic backup and can be deleted manually.

Wi-Fi updates require Android local network access where applicable, a trusted board certificate and a receiver using HTTPS protocol v2. See [receiver setup](examples/C3OtaReceiver/README.md). Legacy HTTP receivers require a separate USB update.

The serial diagnostic is available as source under examples/serial-diagnostic. The old prebuilt image was withdrawn because it contained a local build path. Every app update now requires a matching layout.
