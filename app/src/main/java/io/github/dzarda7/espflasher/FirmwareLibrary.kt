package io.github.dzarda7.espflasher

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class FirmwareEntry(val id: String, val name: String, val chip: String, val size: Int)
data class AppPartition(val offset: Int, val size: Int, val label: String)
data class LayoutRequirement(val fingerprint: String, val flashBytes: Int, val offsets: Set<Int>)

/** App images only. Imports are copied into private storage and checked again before writing. */
class FirmwareLibrary(private val context: Context) {
    private val dir = File(context.filesDir, "firmware-library").apply { mkdirs() }
    private val layouts = File(dir, "layouts").apply { mkdirs() }
    val backups = File(context.noBackupFilesDir, "flash-backups").apply { mkdirs() }

    // Both paths are excluded from backup. Never discard an unverified legacy copy.
    @Synchronized fun backupFiles(): List<File> {
        val old = File(context.filesDir, "flash-backups")
        old.listFiles().orEmpty().filter { it.extension == "bin" }.forEach { bin ->
            val sum = File(bin.path + ".sha256")
            val dest = File(backups, bin.name)
            if (sum.isFile && !dest.exists()) runCatching {
                val hash = sum.readText().trim()
                val data = bin.readBytes()
                require(sha256(data) == hash)
                writeAtomic(dest, data)
                require(sha256(dest.readBytes()) == hash)
                writeAtomic(File(dest.path + ".sha256"), hash.toByteArray())
                if (bin.delete()) sum.delete()
            }
        }
        return listOf(backups, old).flatMap { it.listFiles().orEmpty().toList() }
            .filter { it.extension == "bin" && File(it.path + ".sha256").isFile }
            .sortedByDescending { it.lastModified() }
    }

    fun list(): List<FirmwareEntry> {
        return dir.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { f ->
            runCatching {
                val json = JSONObject(f.readText())
                val id = json.getString("id")
                require(id.matches(Regex("[0-9a-f]{64}")) && File(dir, "$id.bin").isFile)
                FirmwareEntry(id, json.getString("name"), json.getString("chip"), json.getInt("size"))
            }.getOrNull()
        }.filter { it.chip in setOf("ESP32-C3", "ESP32-S3") && it.id !in retiredCatalogIds }.sortedBy { it.name }
    }

    fun import(uri: Uri, name: String): FirmwareEntry {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size() + count <= 16 * 1024 * 1024) { "Image exceeds 16 MB" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } ?: error("Cannot open image")
        return save(bytes, name)
    }

    fun addVerified(bytes: ByteArray, name: String, expectedHash: String): FirmwareEntry {
        require(sha256(bytes) == expectedHash) { "Downloaded SHA-256 does not match the catalog" }
        return save(bytes, name)
    }

    fun addCommunity(item: CommunityItem, bytes: ByteArray): FirmwareEntry {
        require(sha256(bytes) == item.imageHash && imageChip(bytes) == item.chip)
        val layout = parseLayout(item.layout, item.imageHash)
        checkCommunity(context, item.imageHash, item.layout)
        val previous = File(layouts, item.imageHash + ".json")
        require(!previous.isFile || parseLayout(JSONObject(previous.readText()), item.imageHash) == layout) {
            "Catalog conflicts with saved layout"
        }
        val builtIn = catalogLayouts[item.imageHash]
        require(item.imageHash !in retiredCatalogIds && (builtIn == null || builtIn == layout)) {
            "Catalog layout conflicts with a built-in image"
        }
        writeAtomic(File(layouts, item.imageHash + ".community"), item.layout.toString().toByteArray())
        val entry = addVerified(bytes, "${item.name} ${item.version}", item.imageHash)
        if (builtIn == null) writeAtomic(File(layouts, "${entry.id}.json"), item.layout.toString().toByteArray())
        return entry
    }

    private fun save(bytes: ByteArray, name: String): FirmwareEntry {
        val chip = imageChip(bytes)
        require(chip in setOf("ESP32-C3", "ESP32-S3")) { "This library accepts C3 and S3 images only" }
        val id = sha256(bytes)
        require(id !in retiredCatalogIds) { "Retired firmware" }
        val entry = FirmwareEntry(id, name.take(120), chip, bytes.size)
        writeAtomic(File(dir, "$id.bin"), bytes)
        writeAtomic(File(dir, "$id.json"), JSONObject().put("id", id).put("name", entry.name)
            .put("chip", chip).put("size", bytes.size).toString().toByteArray())
        return entry
    }

    fun checkAllowed(entry: FirmwareEntry) {
        require(entry.id.matches(Regex("[0-9a-f]{64}")))
        require(entry.id !in retiredCatalogIds) { "Retired firmware" }
        val community = File(layouts, entry.id + ".community")
        checkCommunity(context, entry.id, if (community.isFile) JSONObject(community.readText()) else null)
    }

    fun read(entry: FirmwareEntry): ByteArray {
        checkAllowed(entry)
        val bytes = File(dir, "${entry.id}.bin").readBytes()
        require(bytes.size == entry.size && sha256(bytes) == entry.id && imageChip(bytes) == entry.chip) {
            "Library image failed integrity check"
        }
        return bytes
    }

    fun layout(entry: FirmwareEntry): LayoutRequirement? {
        catalogLayouts[entry.id]?.let { return it }
        require(entry.id.matches(Regex("[0-9a-f]{64}")))
        val file = File(layouts, "${entry.id}.json")
        if (!file.isFile) return null
        return parseLayout(JSONObject(file.readText()), entry.id)
    }

    fun importLayout(uri: Uri, entry: FirmwareEntry): LayoutRequirement {
        require(!File(layouts, entry.id + ".community").exists() && entry.id !in catalogLayouts) { "Built-in layout cannot be overridden" }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(1024)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(buffer.size() + count <= 16384) { "Manifest exceeds 16 KB" }
                buffer.write(chunk, 0, count)
            }
            buffer.toByteArray()
        } ?: error("Cannot open manifest")
        val requirement = parseLayout(JSONObject(bytes.toString(Charsets.UTF_8)), entry.id)
        writeAtomic(File(layouts, "${entry.id}.json"), bytes)
        return requirement
    }

    companion object {
        private val retiredCatalogIds = setOf(
            "90841cd9f7686e9342b469e9a4dca38858aec1f37a0c46d70987e660b64906d1",
            "dd3fb6c4b3c499cf98f728282cd85ef5cc2252fae5ea5a891b3b70676160f907",
            "40e2d44674b2d49724090ee1804ed54014bf077a14c131925457fc58c1c0e6ea",
            "58960172b3fbb16106a90250d0cc4a7f4735a9a083f751a64bc2019ddb5a254c",
            "7f948d12c4c80d2d565fdfc3b0d4cfc41108a4998db0c99361f0366c202d681f"
        )
        private val catalogLayouts = mapOf(
            "b4c0d8c0dc9665e915efdd080823586e8e29acbfd846be8d5f4ca04702569419" to
                LayoutRequirement("7bd0ed2927fe51019eb0f1e1401282e00f594e56f6696f0794e2812ba53dc9a8", 0x400000, setOf(0x10000)),
            "979f38e76b68593f48f8c00a9414bb33e1c75da44bb39d70c0170cb4463aedd3" to
                LayoutRequirement("78430ced1a1f15564ab7aef456e49880be46384dd67374561017ea7990159447", 0x400000, setOf(0x10000, 0x1f0000)),
            "b55f09b1f9bb28094650f1583d1ff7b345ffa7d7310949e8f2ebc354e2265faf" to
                LayoutRequirement("0620304585f1dcc8caedb5d3cbbc1646a5552105edd3a09a9782fd9ac13a5df0", 0x400000, setOf(0x10000, 0x150000)),
        )

        fun parseLayout(json: JSONObject, imageId: String): LayoutRequirement {
            require(json.getString("image_sha256") == imageId) { "Manifest belongs to another image" }
            val fingerprint = json.getString("partition_entries_sha256")
            require(fingerprint.matches(Regex("[0-9a-f]{64}"))) { "Invalid partition fingerprint" }
            val size = json.getInt("flash_bytes")
            require(size in 0x100000..0x2000000 && size % 4096 == 0) { "Invalid flash size" }
            val array = json.getJSONArray("allowed_offsets")
            require(array.length() in 1..16) { "Invalid offset count" }
            val offsets = (0 until array.length()).map {
                val value = array.getString(it)
                require(value.matches(Regex("0x[0-9a-fA-F]+"))) { "Offsets must be hexadecimal strings" }
                val offset = value.substring(2).toLong(16)
                require(offset in 0x10000L until size.toLong() && offset % 0x10000 == 0L) { "Invalid app offset" }
                offset.toInt()
            }.toSet()
            require(offsets.size == array.length()) { "Duplicate app offset" }
            return LayoutRequirement(fingerprint, size, offsets)
        }

        fun partitionFingerprint(table: ByteArray, flashSize: Int): String {
            appPartitions(table, flashSize)
            var marker = 0
            while (marker < 0xC00 && table[marker] == 0xaa.toByte() && table[marker + 1] == 0x50.toByte()) marker += 32
            require(marker < 0xC00 && table[marker] == 0xeb.toByte() && table[marker + 1] == 0xeb.toByte()) {
                "Partition table must include its MD5 checksum"
            }
            return sha256(table.copyOfRange(0, marker))
        }

        fun checkLayout(requirement: LayoutRequirement, table: ByteArray, flashSize: Int, slot: AppPartition) {
            require(flashSize == requirement.flashBytes) { "Flash size differs from firmware layout" }
            require(partitionFingerprint(table, flashSize) == requirement.fingerprint) { "Partition layout differs from firmware instructions" }
            require(slot in appPartitions(table, flashSize) && slot.offset in requirement.offsets) {
                "Selected app offset is not permitted for this firmware"
            }
        }

        fun checkRevision(image: ByteArray, revision: Int?) {
            fun u16(at: Int) = (image[at].toInt() and 255) or ((image[at + 1].toInt() and 255) shl 8)
            val min = u16(15)
            val max = u16(17)
            if (min == 0 && (max == 0 || max == 0xffff)) return
            val actual = revision ?: error("Cannot verify chip revision")
            require(actual >= min && (max == 0 || max == 0xffff || actual <= max)) { "Unsupported chip revision" }
        }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

        /** Extract only the validated app portion of a pinned factory image. */
        fun extractAppImage(bytes: ByteArray, offset: Int): ByteArray {
            require(offset >= 0 && offset.toLong() + 24 <= bytes.size)
            require(bytes[offset] == 0xe9.toByte()) { "Missing app image" }
            val segments = bytes[offset + 1].toInt() and 255
            require(segments in 1..16)
            var pos = offset + 24
            repeat(segments) {
                require(pos.toLong() + 8 <= bytes.size)
                var length = 0L
                for (i in 0..3) length = length or ((bytes[pos + 4 + i].toLong() and 255) shl (8 * i))
                pos += 8
                require(length <= bytes.size - pos)
                pos += length.toInt()
            }
            val relativeEnd = ((pos - offset + 16) / 16) * 16
            val flag = bytes[offset + 23].toInt() and 255
            require(flag == 0 || flag == 1)
            val end = offset.toLong() + relativeEnd + if (flag == 1) 32 else 0
            require(end <= bytes.size)
            return bytes.copyOfRange(offset, end.toInt()).also { imageChip(it) }
        }

        fun headerChip(bytes: ByteArray): String {
            require(bytes.size >= 24 && (bytes[0].toInt() and 255) == 0xE9) { "Invalid ESP image header" }
            val id = (bytes[12].toInt() and 255) or ((bytes[13].toInt() and 255) shl 8)
            return mapOf(0 to "ESP32", 2 to "ESP32-S2", 5 to "ESP32-C3", 9 to "ESP32-S3",
                12 to "ESP32-C2", 13 to "ESP32-C6", 16 to "ESP32-H2")[id]
                ?: error("Unsupported image chip ID $id")
        }

        fun writeAtomic(file: File, bytes: ByteArray) {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(bytes)
                atomic.finishWrite(stream)
            } catch (e: Exception) {
                atomic.failWrite(stream)
                throw e
            }
        }

        fun imageChip(bytes: ByteArray): String {
            require(bytes.size >= 0x40 && (bytes[0].toInt() and 255) == 0xE9 &&
                bytes[0x20] == 0x32.toByte() && bytes[0x21] == 0x54.toByte() &&
                bytes[0x22] == 0xCD.toByte() && bytes[0x23] == 0xAB.toByte()) {
                "Expected an ESP application image, not a merged image or partition table"
            }
            val segments = bytes[1].toInt() and 255
            require(segments in 1..16) { "Invalid image segment count" }
            var pos = 24
            var checksum = 0xEF
            repeat(segments) {
                require(pos + 8 <= bytes.size) { "Truncated segment header" }
                var length = 0L
                for (i in 0..3) length = length or ((bytes[pos + 4 + i].toLong() and 255) shl (8 * i))
                pos += 8
                require(length <= bytes.size - pos) { "Truncated image segment" }
                val end = pos + length.toInt()
                while (pos < end) { checksum = checksum xor (bytes[pos].toInt() and 255); pos++ }
            }
            val checksumAt = ((pos + 16) / 16) * 16 - 1
            require(checksumAt < bytes.size && (bytes[checksumAt].toInt() and 255) == checksum) {
                "Image checksum failed"
            }
            val hashFlag = bytes[23].toInt() and 255
            require(hashFlag == 0 || hashFlag == 1) { "Unsupported image format" }
            val end = checksumAt + 1
            require(bytes.size == end + if (hashFlag == 1) 32 else 0) { "Unexpected image trailer" }
            if (hashFlag == 1) {
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes.copyOfRange(0, end))
                require(hash.contentEquals(bytes.copyOfRange(end, end + 32))) { "Image SHA-256 failed" }
            }
            return headerChip(bytes)
        }

        /** Standard ESP-IDF partition table at 0x8000. Reject malformed or overlapping entries. */
        fun appPartitions(table: ByteArray, flashSize: Int): List<AppPartition> {
            require(table.size == 4096 && flashSize > 0)
            val ranges = mutableListOf<Pair<Int, Int>>()
            val apps = mutableListOf<AppPartition>()
            fun u32(at: Int): Int = (0..3).fold(0) { n, i -> n or ((table[at + i].toInt() and 255) shl (8 * i)) }
            var terminated = false
            for (i in 0 until 0xC00 step 32) {
                val magic = (table[i].toInt() and 255) or ((table[i + 1].toInt() and 255) shl 8)
                require(magic != 0xFFFF) { "Partition checksum required" }
                if (magic == 0xEBEB) {
                    require((i + 2 until i + 16).all { table[it].toInt() == -1 }) { "Invalid checksum marker" }
                    val md5 = MessageDigest.getInstance("MD5").digest(table.copyOfRange(0, i))
                    require(md5.contentEquals(table.copyOfRange(i + 16, i + 32))) { "Partition table checksum failed" }
                    terminated = true
                    break
                }
                require(magic == 0x50AA) { "Unrecognized partition table at 0x8000" }
                val type = table[i + 2].toInt() and 255
                val subtype = table[i + 3].toInt() and 255
                val offset = u32(i + 4)
                val size = u32(i + 8)
                require(offset >= 0x9000 && size > 0 && offset.toLong() + size <= flashSize &&
                    offset % 4096 == 0 && size % 4096 == 0) { "Invalid partition range" }
                require(offset >= (ranges.lastOrNull()?.second ?: 0x9000)) {
                    "Overlapping partitions"
                }
                ranges.add(offset to offset + size)
                if (type == 0) {
                    require(subtype == 0 || subtype in 0x10..0x1F) { "Unsupported app partition" }
                    require(offset % 0x10000 == 0) { "Invalid app alignment" }
                    val label = table.copyOfRange(i + 12, i + 28).takeWhile { it != 0.toByte() }.toByteArray()
                        .toString(Charsets.US_ASCII)
                    apps.add(AppPartition(offset, size, label))
                }
            }
            require(terminated && apps.isNotEmpty()) { "No valid app partitions at 0x8000" }
            return apps
        }
    }
}
