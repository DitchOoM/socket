@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class, ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.F_GETFD
import platform.posix.fcntl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a close promises while the channel's loop is busy, as it is on a host with few processors. The loop is the test's own and held in a
 * task, so what a close says with it held does not depend on who runs first.
 */
class EpollCloseWithABusyLoopTests {
    private val loops = ChannelLoopGroup(1, "held-loop")

    /** Runs [block] while the one loop of [loops] is inside a task, until the block calls what it is given or ends. */
    private fun whileTheLoopIsHeld(
        bound: BoundIoUringChannel,
        block: suspend CoroutineScope.(letGo: () -> Unit) -> Unit,
    ) = runBlocking {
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
            withTimeout(30_000) {
                inside.await()
                block { release.complete(Unit) }
            }
        } finally {
            release.complete(Unit)
            bound.channel.close()
        }
    }

    private fun isGone(bound: BoundIoUringChannel) = bound.channel.gone.isGone

    @Test
    fun aChannelNobodyWaitedOnIsClosedWhenItsPlainCloseReturns() {
        val bound = boundLoopbackChannel(DatagramWaits.on(loops))
        whileTheLoopIsHeld(bound) {
            bound.channel.close()
            assertTrue(isGone(bound), "the descriptor waits for a loop that never heard of it")
            assertEquals(-1, fcntl(bound.fd, F_GETFD))
        }
    }

    /** The loop watches it: a plain close does not wait for the loop, the suspending one does. */
    @Test
    fun aChannelThatWaitedIsClosedWhenItsSuspendingCloseReturns() {
        val bound = boundLoopbackChannel(DatagramWaits.on(loops))
        // On the loop, for real: the wait is armed before the loop is held, as tasks run in order.
        runBlocking { async(start = CoroutineStart.UNDISPATCHED) { bound.channel.receiveCopied() }.cancelAndJoin() }
        whileTheLoopIsHeld(bound) { letGo ->
            val closing = async(start = CoroutineStart.UNDISPATCHED) { bound.channel.close(Shutdown.Graceful()) }
            assertFalse(isGone(bound), "closed under the loop that watches it")
            assertFalse(closing.isCompleted, "it returned while the loop held the descriptor")
            // What a caller of the plain close can meet.
            val again = assertFailsWith<UdpBindException> { UdpSocket.bind(BindTo.loopback(LocalPort.At(bound.channel.localAddress.port))) }
            assertIs<UdpBindError.AddressInUse>(again.error)
            letGo()
            assertSame(ShutdownReport.Clean.Confirmed, closing.await())
            assertTrue(isGone(bound))
        }
    }

    /** The first wait asks a loop that is busy, and the close comes before the loop ran it: the receive ends, and the descriptor goes. */
    @Test
    fun aCloseBeforeTheLoopHeardOfTheFirstWaitEndsBoth() {
        val bound = boundLoopbackChannel(DatagramWaits.on(loops))
        whileTheLoopIsHeld(bound) { letGo ->
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { bound.channel.receiveCopied() }
            assertFalse(waiting.isCompleted)
            bound.channel.close()
            assertIs<CopiedReceive.Closed>(waiting.await())
            assertFalse(isGone(bound), "closed before the loop said that it does not watch it")
            letGo()
            bound.channel.gone.await()
        }
    }
}
