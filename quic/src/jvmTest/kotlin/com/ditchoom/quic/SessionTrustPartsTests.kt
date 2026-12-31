package com.ditchoom.quic

import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.TrustedRoots
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals

/** A new part of a certificate check is red here until `SessionTrust.of` takes it in: a ticket would be offered under a check it was not won under. */
class SessionTrustPartsTests {
    @Test
    fun noPartOfACheckIsLeftOut() {
        assertEquals(setOf("roots", "hostname", "pins", "verifiers"), partsOf(CertificateCheck.Required::class.java))
        assertEquals(setOf("hashes", "verifiers"), partsOf(CertificateCheck.ShortLivedCertificate::class.java))
        assertEquals(setOf("verifiers"), partsOf(CertificateCheck.VerifiersOnly::class.java))
        assertEquals(setOf("pins", "verifiers"), partsOf(CertificateCheck.PinnedKey::class.java))
        assertEquals(setOf("certificates"), partsOf(TrustedRoots.Only::class.java))
        assertEquals(setOf("certificates"), partsOf(TrustedRoots.SystemAnd::class.java))
        assertEquals(setOf("pins"), partsOf(KeyPins.AnyOf::class.java))
    }

    private fun partsOf(type: Class<*>): Set<String> =
        type.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
}
