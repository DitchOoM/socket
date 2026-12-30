package com.ditchoom.quic

import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerRoots
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals

/** A new part of a certificate check is red here until `SessionTrust.of` takes it in: a ticket would be offered under a check it was not won under. */
class SessionTrustPartsTests {
    @Test
    fun noPartOfACheckIsLeftOut() {
        assertEquals(setOf("roots", "pins", "verifiers"), partsOf(QuicCertificateCheck.Required::class.java))
        assertEquals(setOf("pins", "verifiers"), partsOf(QuicCertificateCheck.PinnedOnly::class.java))
        assertEquals(setOf("verifiers"), partsOf(QuicCertificateCheck.VerifiersOnly::class.java))
        assertEquals(setOf("certificates"), partsOf(ServerRoots.Anchors::class.java))
        assertEquals(setOf("hashes"), partsOf(LeafPins.AnyOf::class.java))
    }

    private fun partsOf(type: Class<*>): Set<String> =
        type.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
}
