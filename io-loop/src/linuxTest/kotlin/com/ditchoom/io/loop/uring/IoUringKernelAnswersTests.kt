@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.eventfd_write
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_enable_rings
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.io.loop.uring.linux.io_uring_prep_send
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import platform.posix.EAGAIN
import platform.posix.EINVAL
import platform.posix.ENOSYS
import platform.posix.MSG_DONTWAIT
import platform.posix.MSG_NOSIGNAL
import platform.posix.MSG_WAITALL
import platform.posix.errno
import platform.posix.pipe
import platform.posix.read
import platform.posix.recv
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the kernel may answer the loop with, and what the callers must not notice of it. */
class IoUringKernelAnswersTests {
    /** Holds the loop inside the preparation of one operation while [queue] sends more, so they all reach the loop in one turn. */
    private suspend fun <R> CoroutineScope.inOneTurn(queue: CoroutineScope.() -> List<Deferred<R>>): List<R> =
        withEnds({ pipe(it) }) { readEnd, writeEnd ->
            val holding =
                async(start = CoroutineStart.UNDISPATCHED) {
                    IoUringManager.submitAndWait { sqe, _ ->
                        memScoped { read(readEnd, allocArray<ByteVar>(1), 1uL) }
                        io_uring_prep_nop(sqe)
                    }
                }
            val queued = queue()
            memScoped { check(write(writeEnd, alloc<ByteVar>().ptr, 1uL) == 1L) { "write() to the pipe failed" } }
            assertEquals(0, withTimeout(WAIT) { holding.await() })
            withTimeout(WAIT) { queued.awaitAll() }
        }

    @Test
    fun moreSocketOperationsInOneTurnThanTheQueueHasPlacesEachRunOnce() =
        onAFreshRing {
            val numbers = 0L until MORE_THAN_THE_QUEUE
            withSockets { near, far ->
                memScoped {
                    val sent = allocArray<LongVar>(MORE_THAN_THE_QUEUE) { value = it.toLong() }
                    val received = allocArray<LongVar>(MORE_THAN_THE_QUEUE)

                    // Every number waits on the socket, so each of the reads takes the next one.
                    val bytes = MORE_THAN_THE_QUEUE * Long.SIZE_BYTES
                    check(write(far, sent, bytes.toULong()) == bytes.toLong()) { "the numbers did not fit into the socket" }
                    val reads =
                        inOneTurn {
                            List(MORE_THAN_THE_QUEUE) { i ->
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    IoUringManager.submitAndWait { sqe, _ ->
                                        io_uring_prep_recv(sqe, near, received + i, Long.SIZE_BYTES.toULong(), MSG_WAITALL)
                                    }
                                }
                            }
                        }
                    assertEquals(setOf(Long.SIZE_BYTES), reads.toSet(), "reads failed because others came with them")
                    assertEquals(numbers.toList(), List(MORE_THAN_THE_QUEUE) { received[it] }.sorted(), "numbers read, each once")

                    // The peer reads while they are written: they do not all fit at once.
                    val arrived =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            List(MORE_THAN_THE_QUEUE) { i ->
                                val got =
                                    IoUringManager.submitAndWait { sqe, _ ->
                                        io_uring_prep_recv(sqe, far, received + i, Long.SIZE_BYTES.toULong(), MSG_WAITALL)
                                    }
                                assertEquals(Long.SIZE_BYTES, got)
                                received[i]
                            }
                        }
                    val writes =
                        inOneTurn {
                            List(MORE_THAN_THE_QUEUE) { i ->
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    IoUringManager.submitAndWait { sqe, _ ->
                                        io_uring_prep_send(sqe, near, sent + i, Long.SIZE_BYTES.toULong(), MSG_NOSIGNAL)
                                    }
                                }
                            }
                        }
                    assertEquals(setOf(Long.SIZE_BYTES), writes.toSet(), "writes failed because others came with them")
                    assertEquals(numbers.toList(), withTimeout(WAIT) { arrived.await() }.sorted(), "numbers written, each once")
                    memScoped {
                        assertEquals(-1L, recv(far, alloc<LongVar>().ptr, 8uL, MSG_DONTWAIT), "a number was written twice")
                    }
                    assertEquals(EAGAIN, errno)
                }
            }
        }

    /**
     * A ring made disabled takes nothing until it is enabled: `io_uring_enter` refuses it, as it does while the kernel has no memory
     * for a request. The loop meets that answer with a full queue and more behind it.
     */
    @Test
    fun operationsTheKernelDoesNotTakeWaitUntilItDoes() =
        onAFreshRing {
            val real = IoUringManager.engine.queueInit
            val made = CompletableDeferred<CPointer<io_uring>>()
            val disabled: QueueInit = { ring, params ->
                // Without SINGLE_ISSUER: this test's thread enables the ring, and would be its one issuer.
                params.pointed.flags = IORING_SETUP_R_DISABLED
                real(ring, params).also { made.complete(ring) }
            }
            withQueueInit(disabled) { engine ->
                val operations =
                    List(MORE_THAN_THE_QUEUE) {
                        async(start = CoroutineStart.UNDISPATCHED) { engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } }
                    }
                val ring = withTimeout(WAIT) { made.await() }
                withTimeout(WAIT) {
                    // The queue is full and the loop has gone round with it: the refusal has been met.
                    while (engine.submissionsPrepared < engine.queueDepth - 1) delay(1)
                    val met = engine.loopTurns
                    while (engine.loopTurns < met + 2) delay(1)
                }
                assertEquals(0, operations.count { it.isCompleted }, "an operation ended although the kernel took none")
                assertEquals(0, io_uring_enable_rings(ring))
                assertEquals(setOf(0), withTimeout(WAIT) { operations.awaitAll() }.toSet())
            }
        }

    /** The kernel stops taking a batch behind an operation it refuses. */
    @Test
    fun operationsBehindOneTheKernelRefusesStillRun() =
        onAFreshRing {
            val ended =
                inOneTurn {
                    List(3) { i ->
                        async(start = CoroutineStart.UNDISPATCHED) {
                            IoUringManager.submitAndWait { sqe, _ ->
                                io_uring_prep_nop(sqe)
                                if (i == 0) sqe.pointed.opcode = NO_SUCH_OPERATION
                            }
                        }
                    }
                }
            assertEquals(listOf(-EINVAL, 0, 0), ended)
        }

    /**
     * A thread that is to wake the loop has read which descriptor to write to and goes on only after the ring was released and the
     * process opened something else.
     */
    @Test
    fun aWakeThatComesAfterTheReleaseWritesToNothingElse() =
        onAFreshRing {
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            assertEquals(0, withTimeout(WAIT) { IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } })
            val read = assertIs<WakeEvent.Open>(IoUringManager.engine.wakeEvent.value).fd
            IoUringManager.engine.releaseIfIdle(IoUringManager.engine.pollerState)
            assertEquals(0, IoUringManager.liveRings, "the ring was not released, so nothing was tested")
            withSockets { near, far ->
                eventfd_write(read, 1u)
                for (end in listOf(near, far)) {
                    memScoped { assertEquals(-1L, recv(end, alloc<LongVar>().ptr, 8uL, MSG_DONTWAIT), "the wake went into a socket") }
                    assertEquals(EAGAIN, errno)
                }
            }
            assertEquals(0, withTimeout(WAIT) { IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } })
        }

    /** A kernel before 5.13, told by the feature bits its ring setup answers: the ring exists, but nothing could wake the loop. */
    @Test
    fun aKernelBefore513IsRefusedWithTheVersionItNeeds() =
        onAFreshRing {
            val real = IoUringManager.engine.queueInit
            val misleading = AtomicInt(1)
            val oldKernel: QueueInit = { ring, params ->
                real(ring, params).also { if (misleading.value == 1) params.pointed.features = FEATURES_OF_5_10 }
            }
            withQueueInit(oldKernel) { engine ->
                val refused =
                    assertFailsWith<IoUringFailure> {
                        withTimeout(WAIT) { engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } }
                    }
                assertEquals(ENOSYS, refused.errno)
                assertTrue("5.13" in refused.message.orEmpty(), "the failure names the kernel it needs: ${refused.message}")
                assertEquals(0, engine.liveRings, "the refused ring was not given back")
                misleading.value = 0
                assertEquals(0, withTimeout(WAIT) { engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } })
            }
        }

    private companion object {
        val WAIT = 10.seconds
        const val MORE_THAN_THE_QUEUE = 2500
        const val IORING_SETUP_R_DISABLED = 0x40u
        const val NO_SUCH_OPERATION: UByte = 255u

        // v5.10 fs/io_uring.c io_uring_create: SINGLE_MMAP, NODROP, SUBMIT_STABLE, RW_CUR_POS, CUR_PERSONALITY, FAST_POLL,
        // POLL_32BITS.
        const val FEATURES_OF_5_10 = 0x7fu
    }
}
