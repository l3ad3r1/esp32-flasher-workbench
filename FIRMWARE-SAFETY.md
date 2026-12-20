# Firmware installation safety

Use Firmware Library for USB app updates. The app checks the image integrity, chip and revision, flash size, partition table checksum and exact partition-entry fingerprint, permitted app offset, and available space. It saves a full-flash backup on the phone before writing and checks SHA-256 readback afterward. Export the backup to safe storage.

The catalog pins the application SHA-256 and the partition layouts used by the corresponding 4 MB upstream distributions. It will reject a board with a different layout. Library updates preserve the bootloader, partition table, and OTA boot selection. A successful write does not select the new app for boot. A matching layout alone cannot prove bootloader compatibility or that an app will start successfully.

For other application images, import a layout manifest supplied by the firmware author. The fingerprint is SHA-256 of the concatenated 32-byte ESP-IDF partition entries before the MD5 marker in the partition table. Example structure, with placeholder hashes that must be replaced

~~~json
{
  "image_sha256": "<64 lowercase hex characters>",
  "partition_entries_sha256": "<64 lowercase hex characters>",
  "flash_bytes": 4194304,
  "allowed_offsets": ["0x10000"]
}
~~~

Only trust manifests from the firmware publisher. Do not generate a manifest from the target board merely to bypass a mismatch. Use the publisher's documented factory installation procedure when the bootloader or partition layout must change. Raw writes are disabled in this build.

Wi-Fi OTA requires the example receiver protocol with partition fingerprint, flash size, slot offset and chip revision reporting. It checks the same layout requirements. Use a trusted local network and unique credentials. OTA does not create or repair partitions. The example receiver has not been hardware-tested.

## Catalog reference

[Licht-Meter PPFD release](https://github.com/JoergSH/Licht-Meter/releases/tag/%23PPFD) supplies the app, bootloader and partition table. The app catalog pins the app hash and partition-entry fingerprint for the 4 MB layout. The publisher's initial installation procedure is required if the device has a different layout. The AS7341 sensor is needed for its measurements.

[7segclock v1.3.0](https://github.com/mcyork/7segclock/releases/tag/v1.3.0) supplies an app image and factory image. The catalog pins the app hash and the partition table extracted from the factory image. The app requires the matching 4 MB min_spiffs layout.

For the pinned S3 Super Mini factory download, the app checks the complete publisher image hash and partition fingerprint, extracts the app at 0x10000, and checks the extracted app hash. Only the app is stored and written. A matching installed partition table and compatible bootloader are still required.
