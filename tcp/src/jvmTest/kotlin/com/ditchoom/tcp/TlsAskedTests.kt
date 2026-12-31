package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What another transport is told of a TCP config's TLS is all that the config asks. */
@OptIn(InternalSocketApi::class)
class TlsAskedTests {
    @Test
    fun aCertificateToShowIsTold() {
        val identity = TlsIdentity.pem("chain".toReadBuffer(), "key".toReadBuffer())
        for (config in listOf(TlsConfig.Default, TlsConfig.Insecure)) {
            assertFalse(config.showsAClientCertificate)
            assertTrue(config.withClientIdentity(identity).showsAClientCertificate)
        }
    }

    /** A new part of a config is red here until every transport with a TLS of its own (HTTP/3 over QUIC) does what it says. */
    @Test
    fun noPartOfAConfigIsLeftOut() {
        val parts =
            TlsConfig::class.java.declaredFields.filterNot {
                it.isSynthetic ||
                    java.lang.reflect.Modifier
                        .isStatic(it.modifiers)
            }
        assertEquals(setOf("certificateCheck", "applicationProtocols", "clientIdentity"), parts.map { it.name }.toSet())
    }
}
