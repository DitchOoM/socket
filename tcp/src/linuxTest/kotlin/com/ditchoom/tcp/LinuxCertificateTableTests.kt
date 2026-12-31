@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.trusttable.CertificateCheckTable
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** TLS over TCP on native Linux in the table of server checks, over both engines. */
class LinuxCertificateTableTests {
    @Test
    fun eachCheckAnswersAsTheTableSaysOverEpollAndTls13() = eachCheck(LinuxEngine.Epoll, TlsVersion.Tls13)

    @Test
    fun eachCheckAnswersAsTheTableSaysOverEpollAndTls12() = eachCheck(LinuxEngine.Epoll, TlsVersion.Tls12)

    @Test
    fun eachCheckAnswersAsTheTableSaysOverIoUringAndTls13() = eachCheck(LinuxEngine.Ring, TlsVersion.Tls13)

    @Test
    fun eachCheckAnswersAsTheTableSaysOverIoUringAndTls12() = eachCheck(LinuxEngine.Ring, TlsVersion.Tls12)

    @Test
    fun noSessionCrossesTwoChecksOverEpollAndTls13() = everyPair(LinuxEngine.Epoll, TlsVersion.Tls13)

    @Test
    fun noSessionCrossesTwoChecksOverEpollAndTls12() = everyPair(LinuxEngine.Epoll, TlsVersion.Tls12)

    @Test
    fun noSessionCrossesTwoChecksOverIoUringAndTls13() = everyPair(LinuxEngine.Ring, TlsVersion.Tls13)

    @Test
    fun noSessionCrossesTwoChecksOverIoUringAndTls12() = everyPair(LinuxEngine.Ring, TlsVersion.Tls12)

    /** A false server learns nothing of who the client is, whatever part of the check refuses it. */
    @Test
    fun aServerThatAnyCheckRefusesNeverSeesTheClientsCertificate() =
        runTestNoTimeSkipping(timeout = 5.minutes) {
            for (tcp in LinuxEngine.entries) {
                for (version in listOf(TlsVersion.Tls12, TlsVersion.Tls13)) {
                    // A resumed session has the certificate that its first connection showed, so each connect that opens counts once.
                    val engine = LinuxTableEngine(tcp, version, presentsAClientCertificate = true)
                    val answers = runCatching { CertificateCheckTable.run(engine) }
                    assertTrue(engine.opened.load() > 0, "the control: some servers pass")
                    assertEquals(
                        engine.opened.load(),
                        engine.clientCertificatesSeen.load(),
                        "over $tcp and $version only the servers that passed saw it",
                    )
                    answers.getOrThrow()
                }
            }
        }

    private fun eachCheck(
        engine: LinuxEngine,
        version: TlsVersion,
    ) = runTestNoTimeSkipping(timeout = 5.minutes) { CertificateCheckTable.run(LinuxTableEngine(engine, version)) }

    private fun everyPair(
        engine: LinuxEngine,
        version: TlsVersion,
    ) = runTestNoTimeSkipping(timeout = 5.minutes) { CertificateCheckTable.runEveryPair(LinuxTableEngine(engine, version)) }
}
