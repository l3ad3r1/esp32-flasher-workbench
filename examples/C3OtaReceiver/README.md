# C3 Wi-Fi OTA receiver

1. Use a 4 MB ESP32-C3 Super Mini. Back up existing firmware first.
2. Open `C3OtaReceiver.ino` in Arduino IDE with the Espressif ESP32 board package. Replace `AP_PASSWORD` and `OTA_TOKEN` with unique values. The token must contain at least 16 printable ASCII characters without spaces.
3. Select **ESP32C3 Dev Module**, verify 4 MB flash, and upload over USB. Keep the accompanying `partitions.csv` in the sketch folder. It reserves two 0x1D0000-byte OTA app slots.
4. Connect the S24 Ultra to the board's **C3-OTA** Wi-Fi access point using the AP password. Stay connected if Android warns that the network has no internet.
5. Open **ESP Flasher → Wi-Fi OTA**. Enter `192.168.4.1` and the OTA token, then tap **Check board**.
6. Select the C3 application `.bin` and tap **Upload OTA**. Keep the phone and board powered and connected until the board reboots.

Use the application binary from the same partition layout, not a merged image, bootloader or partition table. Future firmware must retain the OTA receiver to accept subsequent updates. The example was compiled for ESP32-C3 with Arduino core 2.0.17 using PlatformIO.

## Security and recovery

This local example uses HTTP with a bearer token. Traffic is not encrypted at the application layer. Use the board's password-protected access point on a trusted device. Do not expose the endpoint to the internet or use it on an untrusted LAN. SHA-256 checks transfer integrity and does not authenticate the firmware publisher. Production deployments should use authenticated TLS and signed firmware.

An interrupted upload leaves the previous app slot selected until validation succeeds. A valid image that fails at runtime may still require USB recovery. Automatic rollback depends on the bootloader configuration.
