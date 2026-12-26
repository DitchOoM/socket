@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class, ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.close
import platform.posix.dup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Who may close the descriptor of a datagram channel that waits on a loop, and that somebody always does. */
class EpollDatagramWaitTests {
    @Test
    fun aCloseEndsTheReceiveThatWaitsAndTheDescriptorGoesOnceTheLoopLetGoOfIt() =
        runBlocking {
            withTimeout(30_000) {
                awaitDescriptorClosesEnded() // those of earlier tests
                val before = SeatedDescriptor.heldNow
                val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
                assertEquals(before + 1, SeatedDescriptor.heldNow)
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { socket.receiveCopied() }
                assertFalse(waiting.isCompleted)
                socket.close()
                assertIs<CopiedReceive.Closed>(waiting.await())
                awaitDescriptorClosesEnded()
                assertEquals(before, SeatedDescriptor.heldNow)
            }
        }

    /** Never seated, so the loop has nothing to let go of: it says so all the same, and the descriptor goes. */
    @Test
    fun aSocketThatNeverWaitedIsClosedToo() =
        runBlocking {
            withTimeout(30_000) {
                awaitDescriptorClosesEnded() // those of earlier tests
                val before = SeatedDescriptor.heldNow
                UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral)).close()
                awaitDescriptorClosesEnded()
                assertEquals(before, SeatedDescriptor.heldNow)
            }
        }

    @Test
    fun aCancelledReceiveLeavesTheSocketOpenForTheNext() =
        runBlocking {
            withTimeout(30_000) {
                val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
                async(start = CoroutineStart.UNDISPATCHED) { socket.receiveCopied() }.cancelAndJoin()
                val next = async(start = CoroutineStart.UNDISPATCHED) { socket.receiveCopied() }
                val payload = BufferFactory.deterministic().allocate(1.bytes)
                payload.writeByte(7)
                payload.resetForRead()
                socket.send(socket.localAddress, payload)
                assertIs<CopiedReceive.Received>(next.await())
                socket.close()
                awaitDescriptorClosesEnded()
            }
        }

    /**
     * One descriptor is free: the socket takes it and its loop gets none. The first test of a process meets loops that do not exist yet and is
     * told the shortage; a later one is served by a loop that runs. Neither leaves the descriptor or its count behind.
     */
    @Test
    fun aSocketWhoseLoopCannotBeMadeIsClosedAndSaysWhy() =
        runBlocking<Unit> {
            awaitDescriptorClosesEnded() // those of earlier tests
            val before = SeatedDescriptor.heldNow
            atDescriptorLimit(spare = 1) {
                try {
                    UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral)).close()
                } catch (refused: UdpBindException) {
                    assertIs<UdpBindError.SocketUnavailable>(refused.error)
                }
                withTimeout(30_000) { awaitDescriptorClosesEnded() }
                assertEquals(before, SeatedDescriptor.heldNow)
                val spare = dup(0)
                assertTrue(spare >= 0, "the descriptor was not given back")
                close(spare)
            }
        }
}
