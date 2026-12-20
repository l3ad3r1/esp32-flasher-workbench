# C3 Wi-Fi OTA receiver

Use this example with a **4 MB ESP32-C3 Super Mini** and the Workbench app's HTTPS Wi-Fi OTA screen. The first installation requires USB. Back up the full flash before changing the board's partition table. This project reserves two 0x1D0000-byte application slots.

## Provision one board

Use a private copy of this folder per board. From that folder, run these commands with Python 3.10 or later.

```sh
python -m pip install cryptography platformio
python configure.py
python -m platformio run -e c3
python layout.py
```

PlatformIO uses pioarduino 55.03.37 with Arduino ESP32 3.3.7. The setup script creates a random Wi-Fi password, a separate update token, and a self-signed P-256 server certificate for the IP address `192.168.4.1`. It refuses to overwrite an existing setup.

* Read `AP_PASSWORD` and `OTA_TOKEN` locally in `private_config.h`. Protect this file and your build directory. **The firmware binary contains the credentials and private key.** Never publish the build or submit it to a public catalog.
* Transfer only the public certificate `board.pem` to your phone for pairing. Use a trusted cable or another trusted channel. Do not install it as a system CA.
* Keep the same configuration when rebuilding for this board. The certificate lasts one year. To renew it or replace a compromised key, provision a fresh copy, install over USB and replace the certificate on the phone.

## Install and check

1. Confirm that the connected board is the intended 4 MB C3. Install the full project over USB with `python -m platformio run -e c3 -t upload`. Keep the included `partitions.csv`.
2. Join **C3-OTA** on the phone using `AP_PASSWORD`. Stay connected if Android warns that the network has no internet.
3. Open **Wi-Fi OTA**. Allow local network access if requested, choose `board.pem`, enter `192.168.4.1` and the `OTA_TOKEN`, then tap **Check board**. The older HTTP receiver is incompatible.

## Update over Wi-Fi

1. Rebuild the project and rerun `python layout.py` after each change. Transfer `.pio/build/c3/firmware.bin` and its matching `layout.json` privately to your phone.
2. Import the application in **Firmware Library** and attach its layout manifest. For other trusted C3 applications, use the publisher's manifest for this exact partition table. A merged factory image, bootloader or partition file cannot be used here.
3. In **Wi-Fi OTA**, choose the same app binary, tap **Upload OTA** and confirm. Keep the phone connected and the board powered. After restart, reconnect and check the board again. Future applications need to retain the receiver for further wireless updates.

## Checks and recovery

The receiver accepts authenticated HTTPS requests on port 443. It reports the chip revision and inactive slot at `GET /ota/status`. A raw binary `POST /ota` must match the reported layout fingerprint and slot offset. It checks the image header, byte count, ESP-IDF image validation and SHA-256 of the written bytes before selecting the new boot slot. Keep the board on its private access point. The hash checks transfer integrity only. Choose trusted firmware.

An interrupted upload before slot selection leaves the previous slot selected. A lost response during reboot can mean the update already succeeded. Check the device before retrying. Runtime failures may require USB recovery. Automatic rollback depends on the bootloader configuration. This example has not been tested on physical hardware.
