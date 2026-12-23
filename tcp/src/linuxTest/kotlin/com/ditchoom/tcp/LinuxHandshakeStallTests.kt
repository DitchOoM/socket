@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.withTimeout
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A handshake that runs out of time reports itself ([HandshakeWitness]): the poll(2) of its descriptor says whether the peer
 * went quiet or the poller lost a wake-up. The wait is answered by [HandshakeSeam], so no test waits a real bound.
 */
class LinuxHandshakeStallTests {
    private val tls =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
            tls = TlsConfig.Insecure,
        )

    private suspend fun stalledClient(port: Int): String {
        FailureDetail.clear()
        val answer = TcpConnection.connect(Dial("127.0.0.1", port), tls)
        answer.fold({
            it.close()
            error("a handshake that was never answered connected")
        }, { assertIs<Unreachable>(it) })
        val reports = FailureDetail.recent()
        assertEquals(1, reports.size, "one stalled handshake, one snapshot: $reports")
        return reports.single()
    }

    @Test
    fun aPeerThatNeverAnswersIsReportedQuiet() =
        runTestNoTimeSkipping {
            val peer = RawTcpListener.open()
            HandshakeSeam.wait = { _, _, _ -> true }
            try {
                val report = stalledClient(peer.port)
                assertTrue("client side" in report, report)
                assertTrue("the peer went quiet" in report, report)
                assertTrue("NOT ready" in report, report)
                assertTrue("waits=1 ready=0 timedOut=1" in report, report)
                assertTrue("unsent bytes (SIOCOUTQ)" in report && "tcp state=" in report && "loop: running=" in report, report)
                assertFalse("127.0.0.1" in report, "the snapshot names no address: $report")
            } finally {
                HandshakeSeam.wait = null
                peer.close()
            }
        }

    /** The client's handshake runs inside the dial's budget: what runs out there is the connect, as on the JVM and on Apple. */
    @Test
    fun aClientHandshakeThatRunsOutOfTheDialsBudgetEndsAsTheConnectTimeout() =
        runTestNoTimeSkipping {
            val peer = RawTcpListener.open()
            HandshakeSeam.wait = { _, _, _ -> true }
            try {
                val answer = TcpConnection.connect(Dial("127.0.0.1", peer.port), tls)
                val failure =
                    answer.fold({
                        it.close()
                        error("a handshake that was never answered connected")
                    }, { it })
                val unreachable = assertIs<Unreachable>(failure)
                val timeout = assertIs<TransportFailure.Timeout.Connect>(unreachable.why, "was ${unreachable.why}")
                assertEquals(10.seconds, timeout.deadline)
            } finally {
                HandshakeSeam.wait = null
                peer.close()
            }
        }

    @Test
    fun aDescriptorThatWasReadyWhileTheHandshakeWaitedIsAPollerThatLostAWakeUp() =
        runTestNoTimeSkipping {
            val peer = RawTcpListener.open()
            // The peer's bytes arrive while the handshake is parked and the "poller" never wakes it: the wait times out anyway.
            HandshakeSeam.wait = { fd, _, _ ->
                peer.acceptAndSend(byteArrayOf(0x16, 0x03, 0x03, 0x00, 0x30))
                memScoped {
                    val entry = alloc<pollfd>()
                    entry.fd = fd
                    entry.events = POLLIN.toShort()
                    // A hang guard, not a measured wait: loopback delivers inside the send.
                    check(poll(entry.ptr, 1u, 5_000) == 1) { "the bytes never arrived" }
                }
                true
            }
            try {
                val report = stalledClient(peer.port)
                assertTrue("the poller lost a wake-up" in report, report)
                assertTrue("IS ready" in report, report)
                assertFalse("peer went quiet" in report, report)
            } finally {
                HandshakeSeam.wait = null
                peer.close()
            }
        }

    @Test
    fun aServerWhoseClientNeverSpeaksReportsItselfQuiet() =
        runTestNoTimeSkipping {
            val events = ServerEvents()
            HandshakeSeam.wait = { _, _, _ -> true }
            try {
                withTlsServer(
                    LinuxHandshakeStallTests::class,
                    config =
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(1.seconds)
                            .observe(AllLayers.Info, events.observer),
                ) { port ->
                    val silent = TcpConnection.connect(Dial("127.0.0.1", port)).fold({ it }, { error("no connection: $it") })
                    val refusal = withTimeout(10.seconds) { events.next<HandshakeRefused>() }.failure
                    val text = refusal.message.orEmpty()
                    assertTrue("server side" in text && "the peer went quiet" in text, text)
                    silent.close()
                }
            } finally {
                HandshakeSeam.wait = null
            }
        }
}
