package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.endedByACancel
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.posix.AF_UNIX
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A descriptor's lane holds one waiting operation, which is what lets a close end every one of them: it cancels what each lane holds.
 * The peer says nothing here, so only a cancel ends a wait.
 */
@OptIn(ExperimentalForeignApi::class)
class LinuxDescriptorLanesTests {
    @Test
    fun aSecondOperationInALaneIsRefusedAndACloseEndsTheFirst() =
        withDescriptor { descriptor ->
            val first = descriptor.parkIn(SocketDescriptor.Lane.Write)
            // Not dispatched: an operation that is refused comes back at once, one that waits does not.
            val second = descriptor.waitIn(SocketDescriptor.Lane.Write)
            val refusedAtOnce = second.isCompleted
            descriptor.close()
            assertEndedByTheClose(first)
            assertTrue(refusedAtOnce, "a second operation waits in a lane that is taken")
            assertFailsWith<ConcurrentWait> { second.await() }
        }

    @Test
    fun aLaneIsFreeAgainOnceItsOperationEnded() =
        withDescriptor { descriptor ->
            repeat(2) {
                val waiting = descriptor.parkIn(SocketDescriptor.Lane.Read)
                waiting.cancel()
                withTimeout(HANG_GUARD) { waiting.join() }
                assertEquals(0L, descriptor.inFlight(SocketDescriptor.Lane.Read))
            }
            descriptor.close()
        }

    @Test
    fun aCloseEndsAReadAWriteAndAGoodbyeThatWaitTogether() =
        withDescriptor { descriptor ->
            val waiting = SocketDescriptor.Lane.entries.map { descriptor.parkIn(it) }
            descriptor.close()
            waiting.forEach { assertEndedByTheClose(it) }
        }

    /** What a caller sees of a lane that is taken: a second collector of one listener is refused, as on the JVM, and the first goes on. */
    @Test
    fun aSecondCollectorOfAListenerIsRefusedAndTheFirstGoesOn() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val listener = LinuxTcpListener()
            val connections = listener.bind(BindTo.loopback(LocalPort.Ephemeral), Backlog.OsDefault)
            try {
                val first = async(start = CoroutineStart.UNDISPATCHED) { connections.first().also { it.close() } }
                assertFailsWith<ConcurrentWait> { withTimeout(HANG_GUARD) { connections.first() } }
                assertFalse(first.isCompleted, "the first collector ended with the second")
                val client = connectTcp(Dial("127.0.0.1", listener.port().number), ClientTls.Plaintext) { }
                assertTrue(client.fold({ true }, { false }), "$client")
                withTimeout(HANG_GUARD) { first.await() }
            } finally {
                listener.close()
            }
        }

    private fun withDescriptor(body: suspend (SocketDescriptor) -> Unit) =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val ends = IntArray(2)
            ends.usePinned { assertEquals(0, socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0))) }
            val descriptor = SocketDescriptor()
            descriptor.adopt(ends[0])
            try {
                body(descriptor)
            } finally {
                descriptor.close()
                platform.posix.close(ends[1])
            }
        }

    private fun SocketDescriptor.waitIn(lane: SocketDescriptor.Lane): Deferred<RingCompletion> =
        CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
            withOpen { fd ->
                submit(fd, lane, Expiry.Never) { sqe, open -> io_uring_prep_poll_add(sqe, open, POLLIN.toUInt()) }
            }
        }

    /** [waitIn], once the ring has the operation. */
    private suspend fun SocketDescriptor.parkIn(lane: SocketDescriptor.Lane): Deferred<RingCompletion> {
        val waiting = waitIn(lane)
        withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { while (inFlight(lane) == 0L) yield() } }
        return waiting
    }

    private suspend fun assertEndedByTheClose(waiting: Deferred<RingCompletion>) {
        val ended = assertIs<RingCompletion.Kernel>(withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { waiting.await() } })
        assertTrue(endedByACancel(ended.result), "the wait ended with ${ended.result}, not by the close")
    }

    private companion object {
        val HANG_GUARD = 10.seconds
    }
}
