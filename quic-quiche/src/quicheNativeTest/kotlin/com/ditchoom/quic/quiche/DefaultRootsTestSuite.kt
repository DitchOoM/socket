package com.ditchoom.quic.quiche

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The default trust of a system that keeps its CA certificates in files, macOS and Linux: its own, and what the process's
 * environment names. A member of each system runs it; the iOS family asks the system's trust instead.
 */
abstract class DefaultRootsTestSuite : NativeNamedAnchorsTestSuite() {
    private fun defaultClientOfTheOther() = handshake(options, options, serverIs = other).client

    @Test
    fun theDefaultHoldsTheFileSslCertFileNames() =
        whileTheDefaultFileVouchesForTheOther { assertEquals(Seen.PeerWithCertificate, defaultClientOfTheOther()) }

    @Test
    fun theDefaultHoldsTheDirectoriesSslCertDirNames() {
        val folder = fileWith(TrustTestMaterial.OTHER_HASHED_NAME, TrustTestMaterial.OTHER_CERT).substringBeforeLast('/')
        withEnvironment(mapOf("SSL_CERT_DIR" to "/nowhere:$folder")) { assertEquals(Seen.PeerWithCertificate, defaultClientOfTheOther()) }
    }

    @Test
    fun theDefaultAloneRefusesWhatOnlyTheEnvironmentWouldName() =
        withEnvironment(emptyMap()) { assertEquals(Seen.Refused(UNKNOWN_CA), defaultClientOfTheOther()) }
}
