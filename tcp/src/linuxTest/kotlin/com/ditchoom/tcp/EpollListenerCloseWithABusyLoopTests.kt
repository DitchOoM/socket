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
import com.ditchoom.transport.TransportConfig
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
                val drawn = listener()
                drawn.bind(BindTo.loopback(LocalPort.Ephemeral), Backlog.OsDefault)
                val port = drawn.port()
                drawn.close()
                // Twice: a port the system drew and one that was asked for are let go of differently by the kernel.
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
}
