package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.trusttable.CertificateCheckTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** TLS over Network.framework in the table of server checks. */
class AppleCertificateTableTests {
    @Test
    fun eachCheckAnswersAsTheTableSaysOverTls13() = tabled { CertificateCheckTable.run(NodeTableEngine(TlsVersion.Tls13)) }

    @Test
    fun eachCheckAnswersAsTheTableSaysOverTls12() = tabled { CertificateCheckTable.run(NodeTableEngine(TlsVersion.Tls12)) }

    @Test
    fun noSessionCrossesTwoChecksOverTls13() = tabled { CertificateCheckTable.runEveryPair(NodeTableEngine(TlsVersion.Tls13)) }

    @Test
    fun noSessionCrossesTwoChecksOverTls12() = tabled { CertificateCheckTable.runEveryPair(NodeTableEngine(TlsVersion.Tls12)) }

    @Test
    fun aServerThatAnyCheckRefusesNeverSeesTheClientsCertificateOverTls13() = neverSeen(TlsVersion.Tls13)

    @Test
    fun aServerThatAnyCheckRefusesNeverSeesTheClientsCertificateOverTls12() = neverSeen(TlsVersion.Tls12)

    private fun neverSeen(version: TlsVersion) =
        tabled {
            val engine = NodeTableEngine(version, presentsAClientCertificate = true)
            val answers = runCatching { CertificateCheckTable.run(engine) }
            assertTrue(engine.opened > 0, "the control: some servers pass")
            assertEquals(engine.opened, engine.clientCertificatesSeen, "only the servers that passed saw it")
            answers.getOrThrow()
        }

    private fun tabled(block: suspend () -> Unit) =
        runTestNoTimeSkipping(timeout = 5.minutes) {
            if (cannotCheckTlsChainHere(AppleCertificateTableTests::class)) return@runTestNoTimeSkipping
            block()
        }
}
