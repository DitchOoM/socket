package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals

/** What another transport is told of a TCP config's TLS is all that the config asks. */
@OptIn(InternalSocketApi::class)
class TlsAskedTests {
    @Test
    fun eachCheckAndACertificateToShowAreTold() {
        val anyName = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)
        val identity = TlsIdentity.pem("chain".toReadBuffer(), "key".toReadBuffer())
        assertEquals(TlsAsked.ChainAndName, TlsConfig.Default.asked())
        assertEquals(TlsAsked.ChainWithAnyName, TlsConfig.Default.withCertificateCheck(anyName).asked())
        assertEquals(TlsAsked.Nothing, TlsConfig.Insecure.asked())
        for (config in listOf(TlsConfig.Default, TlsConfig.Insecure)) {
            assertEquals(TlsAsked.ClientCertificate, config.withClientIdentity(identity).asked())
        }
    }

    /** A new part of a config is red here until `asked` says what a transport with a TLS of its own makes of it. */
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
