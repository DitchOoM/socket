@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalDatagramApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/**
 * Edge case F4 (os-edge-case-catalogue 14) for UDP: a program the process starts holds every descriptor that is not close-on-exec, so a
 * datagram socket we close keeps its port taken until that program ends. The port is bound exclusively, so a bind of the same port
 * after our close answers what the program holds. The program is started after the socket exists, as an app that starts a helper does.
 */
class ChildProcessInheritanceTests {
    private val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).leaked()

    private fun <T> okOf(outcome: Outcome<T, Failure>): T? = outcome.fold({ it }, { null })

    @Test
    fun aClosedChannelsPortIsFreeAgainWhileAProgramWeStartedLives() =
        runTest {
            // Asked before any socket is bound: a host that starts no program (a browser, wasmJs, which has no UDP either) skips here.
            val probe = startIdleChild()
            if (probe == null) {
                recordSkip(
                    ChildProcessInheritanceTests::class,
                    SkipReason.TransportUnavailable("this host starts no program"),
                    gate = SkipGate.HostCannotProvideIt("starting a program"),
                )
                return@runTest
            }
            probe.stop()
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            // On a port no system hands out: the number is bound again below, and the system's own pick, closed, is the next outgoing connection's.
            val first =
                onAPortNoSystemHandsOut { number ->
                    okOf(owner.bindUdp(BindTo.loopback(LocalPort.At(Port(number)))))
                }
            val port = first.localAddress.port.number
            // The program is started after the socket exists, as an app that starts a helper does.
            val child = assertNotNull(startIdleChild(), "this host started a program a moment ago")
            try {
                // The close that waits for the system to have the socket back; a plain one promises no free port (see Datagrams.close).
                assertSame(ShutdownReport.Clean.Confirmed, first.close(Shutdown.Immediate))
                val again = owner.bindUdp(BindTo.loopback(LocalPort.At(Port(port))))
                assertNotNull(okOf(again), "port $port is still held after close: $again")
            } finally {
                child.stop()
                owner.shutdown()
            }
        }
}
