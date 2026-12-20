package io.github.dzarda7.espflasher

import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSignatureTest {
    private val sample = requireNotNull(javaClass.getResourceAsStream("/catalog.sig")).use { it.readBytes() }
    private val time = sample.decodeToString().lines()[1].toLong()

    @Test fun verifiesPublishedRelease() {
        val index = CatalogSignature.verify(sample, time)
        assertTrue(index.json.decodeToString().contains("\"revoked\""))
    }

    @Test fun rejectsChangesAndRollback() {
        val corrupt = sample.copyOf()
        corrupt[corrupt.lastIndex - 3] = (corrupt[corrupt.lastIndex - 3].toInt() xor 1).toByte()
        assertTrue(runCatching { CatalogSignature.verify(corrupt, time) }.isFailure)
        assertTrue(runCatching { CatalogSignature.verify(sample, time, time + 1) }.isFailure)
        assertTrue(runCatching { CatalogSignature.verify(sample, time - 301) }.isFailure)
        assertTrue(runCatching { CatalogSignature.verify(sample, time + 90 * 86400 + 1) }.isFailure)
    }
}
