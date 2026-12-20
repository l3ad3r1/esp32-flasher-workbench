package io.github.dzarda7.espflasher

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal data class SignedIndex(val issued: Long, val json: ByteArray)

internal object CatalogSignature {
    private const val KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEzaX3b9sx1VJYuHHWTz7bKq6+Rm0IloVu5oanSp2VzEO0Ju5/MTurPIyDfKcfPtCedPS/FsaJvq3rwPvPE0YzVw=="
    private val decode = Base64.getDecoder()
    fun verify(bytes: ByteArray, now: Long = System.currentTimeMillis() / 1000, minimum: Long = 0): SignedIndex {
        require(bytes.size in 1..1500000)
        val fields = String(bytes, Charsets.US_ASCII).split('\n', limit = 5)
        require(fields.size == 4 && fields[2].matches(Regex("[0-9a-f]{40}"))) { "Invalid catalog" }
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode.decode(KEY))))
        val start = fields[0].length + 1
        verifier.update(bytes, start, bytes.size - start)
        require(verifier.verify(decode.decode(fields[0]))) { "Invalid catalog signature" }
        val issued = fields[1].toLong()
        require(issued >= minimum && issued in (now - 90 * 86400)..(now + 300)) { "Stale or future catalog" }
        return SignedIndex(issued, decode.decode(fields[3]).also { require(it.size <= 1048576) })
    }
}
