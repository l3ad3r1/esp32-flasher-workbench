package io.github.dzarda7.espflasher

import org.junit.Assert.*
import org.junit.Test

class OtaPolicyTest {
    @Test fun onlyCanonicalPrivateBoardAddresses() {
        for (address in listOf("192.168.4.1", "10.0.0.1", "172.31.255.254")) assertTrue(privateAddress(address))
        for (address in listOf("127.0.0.1", "172.32.0.1", "10.1.1.256", "192.168.004.1", "10.0.0.1:80",
                "http://192.168.4.1", "10.1.1.1/path", "10.1.1.1@example.org")) assertFalse(privateAddress(address))
    }

    @Test fun rejectsMissingOrUntrustedCertificate() {
        assertTrue(runCatching { boardTls(byteArrayOf()) }.isFailure)
        val factory = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as java.security.KeyStore?)
        val root = factory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>()
            .first().acceptedIssuers.first { it.basicConstraints >= 0 }
        assertTrue(runCatching { boardTls(root.encoded) }.isFailure)
    }

    @Test fun cappedResponse() {
        assertEquals(4096, bounded(ByteArray(4096).inputStream(), 4096).size)
        assertThrows(IllegalArgumentException::class.java) { bounded(ByteArray(4097).inputStream(), 4096) }
    }
}
