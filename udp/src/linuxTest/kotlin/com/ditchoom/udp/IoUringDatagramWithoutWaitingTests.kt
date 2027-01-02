@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A send never waits: it is one non-blocking `sendmsg` on the caller's thread, with no hand-off to the ring's thread and back. A
 * receive from a socket that already holds a datagram finishes on the caller's thread too; only a socket with no datagram sends
 * its caller to the ring to wait.
 *
 * "Did not suspend" is observed with an undispatched coroutine: it runs on the test's thread until its first
 * suspension, so one that is complete as soon as `async` returns never suspended.
 */
@OptIn(ExperimentalDatagramApi::class)
class IoUringDatagramWithoutWaitingTests {
    private fun payload(text: String): PlatformBuffer {
        val bytes = text.encodeToByteArray()
        val buf = BufferFactory.deterministic().allocate(bytes.size.bytes)
        buf.writeBytes(bytes)
        buf.resetForRead()
        return buf
    }

    private fun CopiedReceive.text(): String {
        val datagram = assertIs<CopiedReceive.Received>(this).datagram
        return datagram.payload.readText(datagram.payload.remaining())
    }

    @Test
    fun aSendToASocketWithRoomIsSentOnTheCallersThread() =
        runBlocking {
            withTimeout(30_000) {
                val sender = boundLoopbackIoUringChannel()
                val receiver = boundLoopbackIoUringChannel()
                try {
                    // A send is not a suspend function: the answer is back when the call returns, with no hand-off to the ring.
                    assertSame(
                        DatagramSend.Sent,
                        sender.channel.send(receiver.channel.localAddress, payload("now"), DatagramSendOptions.Default),
                    )
                    assertEquals("now", receiver.channel.receiveCopied().text())
                } finally {
                    sender.channel.close()
                    receiver.channel.close()
                }
            }
        }

    @Test
    fun aReceiveOfAQueuedDatagramDoesNotSuspend() =
        runBlocking {
            withTimeout(30_000) {
                val sender = boundLoopbackIoUringChannel()
                val receiver = boundLoopbackIoUringChannel()
                try {
                    sender.channel.send(receiver.channel.localAddress, payload("queued"), DatagramSendOptions.Default)
                    awaitReadable(receiver.fd)
                    val received = async(start = CoroutineStart.UNDISPATCHED) { receiver.channel.receiveCopied() }
                    assertTrue(received.isCompleted, "the receive suspended although a datagram was queued")
                    assertEquals("queued", received.await().text())
                } finally {
                    sender.channel.close()
                    receiver.channel.close()
                }
            }
        }

    @Test
    fun aReceiveFromAnEmptySocketWaitsForTheDatagram() =
        runBlocking {
            withTimeout(30_000) {
                val sender = boundLoopbackIoUringChannel()
                val receiver = boundLoopbackIoUringChannel()
                try {
                    val received = async(start = CoroutineStart.UNDISPATCHED) { receiver.channel.receiveCopied() }
                    // Undispatched: the receive is submitted and suspended when async returns, before the datagram is sent.
                    assertFalse(received.isCompleted, "a receive from an empty socket returned without a datagram")
                    sender.channel.send(receiver.channel.localAddress, payload("later"), DatagramSendOptions.Default)
                    assertEquals("later", received.await().text())
                } finally {
                    sender.channel.close()
                    receiver.channel.close()
                }
            }
        }

    /**
     * More than two bursts, so the receives that wait once between bursts are covered with datagrams queued.
     * Each datagram arrives exactly once; their order is not asserted, because UDP promises none (loopback
     * queues per CPU, and a sender that moves between two can be overtaken).
     */
    @Test
    fun aBacklogLongerThanABurstIsDeliveredWhole() =
        runBlocking {
            withTimeout(30_000) {
                val sender = boundLoopbackIoUringChannel()
                val receiver = boundLoopbackIoUringChannel()
                try {
                    val expected = List(BACKLOG) { "datagram-$it" }
                    expected.forEach { sender.channel.send(receiver.channel.localAddress, payload(it), DatagramSendOptions.Default) }
                    val received = List(BACKLOG) { receiver.channel.receiveCopied().text() }
                    assertEquals(expected.sorted(), received.sorted())
                } finally {
                    sender.channel.close()
                    receiver.channel.close()
                }
            }
        }

    @Test
    fun aClosedChannelReportsClosedRatherThanTheDatagramItStillHolds() =
        runBlocking {
            withTimeout(30_000) {
                val sender = boundLoopbackIoUringChannel()
                val receiver = boundLoopbackIoUringChannel()
                try {
                    sender.channel.send(receiver.channel.localAddress, payload("unread"), DatagramSendOptions.Default)
                    receiver.channel.close()
                    val afterClose = receiver.channel.receiveCopied()
                    assertTrue(afterClose is CopiedReceive.Closed, "a closed channel delivered $afterClose")
                } finally {
                    sender.channel.close()
                    receiver.channel.close()
                }
            }
        }

    /** Loopback delivery can trail the `sendmsg` that caused it, so "queued" is asked of the kernel, not assumed. */
    private fun awaitReadable(fd: Int) =
        memScoped {
            val watched = alloc<pollfd>()
            watched.fd = fd
            watched.events = POLLIN.convert()
            assertEquals(1, poll(watched.ptr, 1u, 5_000), "no datagram became readable")
        }

    private companion object {
        const val BACKLOG = 150
    }
}
