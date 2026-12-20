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
