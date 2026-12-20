package io.github.dzarda7.espflasher

import java.net.HttpURLConnection
import java.net.URL

data class CatalogImage(
    val name: String, val url: String, val sha256: String, val note: String,
    val icon: String, val creator: String, val repository: String, val documentation: String,
    val category: String, val chip: String = "ESP32-C3", val mergedSha256: String? = null
)

/** Pinned upstream application images. Downloads never write to a board. */
val firmwareCatalog = listOf(


    CatalogImage(
        "ESP32 Bit Pirate 1.9 · S3 Super Mini",
        "https://github.com/geo-tp/ESP32-Bit-Pirate/releases/download/v1.9/bit_pirate_19_s3-supermini.bin",
        "b4c0d8c0dc9665e915efdd080823586e8e29acbfd846be8d5f4ca04702569419",
        "Multi-protocol hardware debugging workbench. Requires the matching 4 MB S3 Super Mini layout.",
        "🔌", "geo-tp", "https://github.com/geo-tp/ESP32-Bit-Pirate",
        "https://geo-tp.github.io/ESP32-Bit-Pirate/webflasher/", "Hardware tools", "ESP32-S3",
        "006e200d570dcb4e50b7e047b9c4b32a713faf5bcdf45d70d28325f258ca3f2f",
    ),

    CatalogImage(
        "7segclock 1.3.0 · C3 Super Mini",
        "https://github.com/mcyork/7segclock/releases/download/v1.3.0/firmware.bin",
        "979f38e76b68593f48f8c00a9414bb33e1c75da44bb39d70c0170cb4463aedd3",
        "An NTP-synchronized clock for four WS2812 seven-segment digits. Configure time zone, colors and wiring through its web interface. Requires the matching min_spiffs layout.",
        "🕒", "mcyork and contributors", "https://github.com/mcyork/7segclock",
        "https://github.com/mcyork/7segclock#readme", "Clocks",
    ),
    CatalogImage(
        "Licht-Meter · PPFD · C3 Super Mini",
        "https://github.com/JoergSH/Licht-Meter/releases/download/%23PPFD/firmware.bin",
        "b55f09b1f9bb28094650f1583d1ff7b345ffa7d7310949e8f2ebc354e2265faf",
        "Measures light spectrum and PPFD with an AS7341 sensor. Requires the project hardware and matching partition layout. The publisher also supplies a bootloader and partition table for initial setup.",
        "☀️", "JoergSH and contributors", "https://github.com/JoergSH/Licht-Meter",
        "https://github.com/JoergSH/Licht-Meter#readme", "Light sensing",
    ),
)

fun downloadCatalogImage(item: CatalogImage, library: FirmwareLibrary): FirmwareEntry {
    require(item in firmwareCatalog)
    var url = URL(item.url)
    val hosts = setOf("micropython.org", "github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "github-releases.githubusercontent.com")
    repeat(6) {
        require(url.protocol == "https" && url.host in hosts) { "Untrusted download host" }
        val connection = url.openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("User-Agent", "ESP-Flasher-Android")
        try {
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location") ?: error("Missing redirect")
                url = URL(url, location)
            } else {
                require(code == 200) { "Download returned HTTP $code" }
                val bytes = connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= 16 * 1024 * 1024) { "Download exceeds 16 MB" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val app = if (item.mergedSha256 != null) {
                    require(FirmwareLibrary.sha256(bytes) == item.mergedSha256) { "Factory image SHA-256 mismatch" }
                    val layout = library.layout(FirmwareEntry(item.sha256, item.name, item.chip, 0))
                        ?: error("Missing approved partition layout")
                    require(bytes.size > 0x10000 && layout.flashBytes == 0x400000) { "Invalid factory image" }
                    val table = bytes.copyOfRange(0x8000, 0x9000)
                    require(FirmwareLibrary.partitionFingerprint(table, layout.flashBytes) == layout.fingerprint) {
                        "Factory partition layout mismatch"
                    }
                    FirmwareLibrary.extractAppImage(bytes, 0x10000)
                } else bytes
                require(FirmwareLibrary.imageChip(app) == item.chip) { "Firmware chip mismatch" }
                return library.addVerified(app, item.name, item.sha256)
            }
        } finally { connection.disconnect() }
    }
    error("Too many download redirects")
}
