@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.leakkit.leaked
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A listener's descriptor is closed by its loop, which may be busy; its port must not wait for that: the listening ends with the close, and
 * the same port can be listened on again at once. The loop is the test's own and held in a task.
 */
class EpollListenerCloseWithABusyLoopTests {
    private val loops = ChannelLoopGroup(1, "held-loop")

    private val config = TcpConfig.server(TransportConfig.Default.leaked())

    private fun listener() = LinuxAccepting(config, EpollListenerEngine(loops), LinuxServerTls::of)

    @Test
    fun aStoppedListenersPortCanBeListenedOnWhileItsLoopIsBusy() =
        runTest {
            val inside = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            loops.next { throw it }.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        inside.complete(Unit)
                        runBlocking { release.await() }
                    }

                    override fun gone(end: LoopStopped) = Unit
                },
            )
            try {
                inside.await()
                // On a port no system hands out: it is bound again below, and the system's own pick, closed, is the next outgoing connection's.
                val port = onAPortNoSystemHandsOut { number -> bindOrNull(number) }
                // Twice: the port of the first listener let go of, and of one that was asked for once before.
                repeat(2) {
                    val named = listener()
                    named.bind(BindTo.loopback(LocalPort.At(port)), Backlog.OsDefault)
                    assertEquals(port, named.port())
                    named.close()
                }
            } finally {
                release.complete(Unit)
            }
        }

    /** The port [number] once a listener held it and was closed with the busy loop, or null when another process holds it. */
    private suspend fun bindOrNull(number: Int): com.ditchoom.address.Port? {
        val first = listener()
        return try {
            first.bind(BindTo.loopback(LocalPort.At(com.ditchoom.address.Port(number))), Backlog.OsDefault)
            first.port()
        } catch (e: TransportException) {
            if (e.failure is TransportFailure.Listen.AddressInUse) null else throw e
        } finally {
            first.close()
        }
    }
}
