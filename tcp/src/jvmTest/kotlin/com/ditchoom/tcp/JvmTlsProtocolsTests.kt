package com.ditchoom.tcp

import com.ditchoom.transport.tls.MinimumTlsVersion
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The protocols a JVM or Android client switches on: the runtime's own, minus every version below the stated lowest ([clientMinimumTlsVersion]). */
class JvmTlsProtocolsTests {
    /** What an Android release that still enables TLS 1.0 and 1.1 by default reports, as every JSSE provider spells them. */
    private val older = arrayOf("SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")

    @Test
    fun theClientFloorIsTls12() = assertEquals(MinimumTlsVersion.Tls12, clientMinimumTlsVersion)

    @Test
    fun aRuntimeThatEnablesTls10AndTls11LosesThem() =
        assertContentEquals(arrayOf("TLSv1.2", "TLSv1.3"), enabledAtLeast(clientMinimumTlsVersion, older))

    @Test
    fun nothingIsSwitchedOnThatTheEngineDidNotHave() =
        assertContentEquals(arrayOf("TLSv1.2"), enabledAtLeast(MinimumTlsVersion.Tls12, arrayOf("TLSv1.1", "TLSv1.2")))

    @Test
    fun aRuntimeWithNothingAtTheFloorLeavesNothing() =
        assertContentEquals(emptyArray<String>(), enabledAtLeast(MinimumTlsVersion.Tls12, arrayOf("TLSv1", "TLSv1.1")))

    @Test
    fun aServerOfTls13OnlyKeepsOnlyTls13() = assertContentEquals(arrayOf("TLSv1.3"), enabledAtLeast(MinimumTlsVersion.Tls13, older))

    /** The engine of this JDK: every version it supports, the old ones too, is cut at the floor. */
    @Test
    fun everyVersionTheJdkSupportsIsCutAtTheFloor() {
        val supported = SSLContext.getDefault().createSSLEngine().supportedProtocols
        val kept = enabledAtLeast(clientMinimumTlsVersion, supported).toSet()
        assertEquals(supported.toSet().intersect(setOf("TLSv1.2", "TLSv1.3")), kept)
    }
}
