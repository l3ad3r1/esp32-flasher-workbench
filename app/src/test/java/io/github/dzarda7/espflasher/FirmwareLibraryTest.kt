package io.github.dzarda7.espflasher

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class FirmwareLibraryTest {
    @Test fun catalogHasPinnedHttpsImages() {
        assertEquals(3, firmwareCatalog.size)
        firmwareCatalog.forEach {
            assertTrue(it.url.startsWith("https://"))
            assertTrue(it.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(it.icon.isNotBlank() && it.creator.isNotBlank() && it.note.isNotBlank())
            assertTrue(it.repository.startsWith("https://github.com/"))
            assertTrue(it.documentation.startsWith("https://"))
        }
    }

    @Test fun bundledImagesMatchTheirTargets() {
        val dir = File("src/main/assets/library")
        assertEquals("ESP32-C3", FirmwareLibrary.imageChip(File(dir, "c3-diagnostic.bin").readBytes()))
    }

    @Test fun corruptedImageIsRejected() {
        val image = File("src/main/assets/library/c3-diagnostic.bin").readBytes()
        image[100] = (image[100].toInt() xor 1).toByte()
        assertTrue(runCatching { FirmwareLibrary.imageChip(image) }.isFailure)
    }

    @Test fun partitionTableChecksBoundsAndChecksum() {
        val table = ByteArray(4096) { 0xff.toByte() }
        fun put32(at: Int, value: Int) {
            for (i in 0..3) table[at + i] = (value shr (8 * i)).toByte()
        }
        table[0] = 0xaa.toByte(); table[1] = 0x50
        table[2] = 0; table[3] = 0
        put32(4, 0x10000); put32(8, 0x100000)
        table[32] = 0xeb.toByte(); table[33] = 0xeb.toByte()
        val digest = MessageDigest.getInstance("MD5").digest(table.copyOfRange(0, 32))
        digest.copyInto(table, 48)
        val slot = FirmwareLibrary.appPartitions(table, 0x400000).single()
        assertEquals(0x10000, slot.offset)
        val layout = LayoutRequirement(FirmwareLibrary.partitionFingerprint(table, 0x400000), 0x400000, setOf(0x10000))
        FirmwareLibrary.checkLayout(layout, table, 0x400000, slot)
        assertTrue(runCatching { FirmwareLibrary.checkLayout(layout, table, 0x800000, slot) }.isFailure)
        assertTrue(runCatching { FirmwareLibrary.checkLayout(layout.copy(offsets = setOf(0x20000)), table, 0x400000, slot) }.isFailure)
        assertTrue(runCatching { FirmwareLibrary.checkLayout(layout.copy(fingerprint = "0".repeat(64)), table, 0x400000, slot) }.isFailure)
        table[8] = 1
        assertTrue(runCatching { FirmwareLibrary.appPartitions(table, 0x400000) }.isFailure)
    }

    @Test fun revisionLimitsAreEnforced() {
        val image = ByteArray(24)
        image[15] = 3
        image[17] = 99
        FirmwareLibrary.checkRevision(image, 3)
        assertTrue(runCatching { FirmwareLibrary.checkRevision(image, 2) }.isFailure)
        assertTrue(runCatching { FirmwareLibrary.checkRevision(image, 100) }.isFailure)
        assertTrue(runCatching { FirmwareLibrary.checkRevision(image, null) }.isFailure)
    }

    @Test fun factoryExtractionKeepsOnlyTheApp() {
        val image = File("src/main/assets/library/c3-diagnostic.bin").readBytes()
        val factory = ByteArray(0x10000) + image + ByteArray(64)
        assertArrayEquals(image, FirmwareLibrary.extractAppImage(factory, 0x10000))
        assertTrue(runCatching { FirmwareLibrary.extractAppImage(factory, 0) }.isFailure)
    }
}
