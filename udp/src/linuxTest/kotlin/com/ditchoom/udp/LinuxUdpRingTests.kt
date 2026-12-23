@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What UDP sockets ask of the ring they share. */
@OptIn(ExperimentalDatagramApi::class)
class LinuxUdpRingTests {
    /** An idle socket's receive stays with the kernel: nothing wakes the loop for it until a datagram, a cancel or a close does. */
    @Test
    fun anIdleReceiveHasNoDeadline() =
        runBlocking {
            IoUringManager.cleanup()
            val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
            val receiver = launch(start = CoroutineStart.UNDISPATCHED) { socket.receiveCopied() }
            IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
            val held = IoUringManager.diagnosticSnapshot().lines().filter { "op=RECVMSG" in it }
            receiver.cancelAndJoin()
            socket.close()
            assertEquals(1, held.size, "the receive is with the kernel: $held")
            assertTrue("deadline=none" in held.single(), held.single())
        }

    /** A socket that only sent has no receive for its close to end, so the close's wake-up is alone on the ring. */
    @Test
    fun theRingGoesWithTheLastSocket() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
            val payload =
                BufferFactory.deterministic().allocate(1.bytes).apply {
                    writeBytes("x".encodeToByteArray())
                    resetForRead()
                }
            IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
            socket.send(socket.localAddress, payload)
            socket.close()
            assertEquals(0, IoUringManager.liveRings)
        }
}
