@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.write
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.posix.AF_UNIX
import platform.posix.EAGAIN
import platform.posix.ECANCELED
import platform.posix.EINTR
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.F_GETFD
import platform.posix.SOCK_STREAM
import platform.posix.fcntl
import platform.posix.pthread_self
import platform.posix.recv
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * TCP on Linux tries the socket on the caller's thread (`send`/`sendmsg`, `recv`) and waits through its engine only when
 * the socket would block. Each test pins one contract that moving the syscall onto the caller's thread must keep.
 */
internal abstract class LinuxDirectTcpContract(
    private val engine: LinuxEngine,
) {
    protected suspend fun <T> withPair(
        config: TransportConfig = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
        block: suspend (client: TcpConnection, peer: TcpConnection) -> T,
    ): T {
        val server = engine.listener()
        val accepted = server.bindLoopback()
        val serverSide = CompletableDeferred<TcpConnection>()
        val collection = CoroutineScope(Dispatchers.Default).launch { accepted.collect { serverSide.complete(it) } }
        val client = engine.client(config)
        try {
            client.open(Dial("127.0.0.1", server.port()))
            return block(client, serverSide.await())
        } finally {
            collection.cancel()
            serverSide.takeIf { it.isCompleted }?.await()?.close()
            client.close()
            server.close()
        }
    }

    private fun filled(
        size: Int,
        seed: Int,
    ): PlatformBuffer {
        val b = BufferFactory.Default.allocate(size.bytes)
        for (i in 0 until size) b.writeByte(((i * 31 + seed) and 0xFF).toByte())
        b.resetForRead()
        return b
    }

    /** Reads exactly [size] bytes from [from], handing every byte to [onByte] with its stream index. */
    private suspend fun drain(
        from: TcpConnection,
        size: Int,
        onByte: (index: Int, value: Byte) -> Unit,
    ) {
        var got = 0
        while (got < size) {
            val data =
                try {
                    from.readBuffer(10.seconds)
                } catch (e: TransportException) {
                    if (e.failure !is TransportFailure.Closed) throw e
                    error("stream ended after $got of $size bytes: $e")
                }
            try {
                while (data.remaining() > 0) onByte(got++, data.readByte())
            } finally {
                data.freeIfNeeded()
            }
        }
    }

    /**
     * Order, short writes and exactly-once completion: 32 writers each send 64 KiB records while nobody reads, so
     * the send buffer fills (short sends, then the ring), queued writes pack into later gathers and thousands of
     * writes complete off the caller's stack. Each writer's records arrive whole and in its own order (a record
     * never interleaves with another's), and every write completes once (a second resume would crash).
     */
    @Test
    fun manyWritersFillingTheSendBufferDeliverEveryRecordWholeAndInOrder() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withPair { client, peer ->
                val writers = 32
                val perWriter = 8
                val record = 64 * 1024
                val jobs =
                    (0 until writers).map { w ->
                        async(Dispatchers.Default) {
                            for (n in 0 until perWriter) {
                                val b = filled(record, w * 8 + n)
                                client.writeFully(b, 30.seconds)
                                b.freeIfNeeded()
                            }
                        }
                    }
                val total = writers * perWriter * record
                var index = 0
                var current = -1
                val seen = IntArray(writers) // records completed per writer
                drain(peer, total) { i, v ->
                    index = i
                    val inRecord = i % record
                    if (inRecord == 0) {
                        // A record's first byte names its writer and sequence: seed = w * 8 + n, byte 0 = seed.
                        current = v.toInt() and 0xFF
                    }
                    val seed = current
                    check(v == ((inRecord * 31 + seed) and 0xFF).toByte()) { "byte $i of a record is not that record's" }
                    if (inRecord == record - 1) {
                        val w = seed / 8
                        assertEquals(seen[w], seed % 8, "writer $w's records arrived out of order")
                        seen[w]++
                    }
                }
                jobs.awaitAll()
                assertTrue(seen.all { it == perWriter }, "every record arrived: ${seen.toList()} / $index")
            }
        }

    /**
     * A write the kernel took only part of goes straight to the ring: no second send is tried. The sink reads the
     * write's buffer once per send it makes ([ProbeWrite.accesses]): one inline attempt, then the ring's `sendmsg`.
     */
    @Test
    fun aShortSendGoesStraightToTheRing() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            SinkRig().use { rig ->
                val big = ProbeWrite(filled(BIG, 1))
                big.go(rig.writer)
                assertEquals(2, big.accesses, "one inline send (short), then the ring; a retry inline would make 3")
                rig.drain(BIG) { i, v -> check(v == ((i * 31 + 1) and 0xFF).toByte()) }
                withTimeout(10.seconds) { big.finished.await() }
                assertTrue(big.done)
            }
        }

    /**
     * Inline sending is bounded: each write's send queues the next, so a caller that kept going would send them all
     * on its own thread. It sends [INLINE_GATHERS] gathers, then the ring takes the rest; none is lost or sent twice.
     */
    @Test
    fun aCallerSendsAtMostItsBudgetOfGathersInlineThenTheRingTakesTheRest() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            SinkRig().use { rig ->
                val count = 40
                val writes = ArrayList<ProbeWrite>()
                for (k in 0 until count) {
                    writes += ProbeWrite(filled(8, k)) { if (k + 1 < count) writes[k + 1].go(rig.writer) }
                }
                val caller = pthread_self()
                writes[0].go(rig.writer)
                // Counted by the thread each completed on, not by how many are done when go returns: the ring runs on
                // another thread meanwhile and may already have finished the rest.
                assertEquals(INLINE_GATHERS, writes.count { it.completedOn == caller }, "gathers completed on the caller's thread")
                withTimeout(10.seconds) { writes.last().finished.await() }
                assertTrue(writes.all { it.done }, "every write completed")
                rig.drain(count * 8) { i, v -> check(v == (((i % 8) * 31 + i / 8) and 0xFF).toByte()) { "byte $i out of order" } }
            }
        }

    /**
     * The budget holds when the ring's answer is there before the caller awaits it: a gather sent that way must not
     * continue on the caller's thread, or its completion would write the rest of the queue there (a fresh budget each
     * time). The ring here completes without suspending, which is what a completion that beat the await does.
     */
    @Test
    fun aRingGatherThatCompletesBeforeItIsAwaitedStillDoesNotContinueOnTheCaller() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val completesAtOnce =
                RingSend { _, fd, first, count, _ ->
                    withVectors(first, count) { message ->
                        platform.posix.sendmsg(fd, message.ptr.reinterpret(), platform.posix.MSG_NOSIGNAL).toInt()
                    }
                }
            SinkRig(completesAtOnce).use { rig ->
                val count = 40
                val writes = ArrayList<ProbeWrite>()
                for (k in 0 until count) {
                    writes += ProbeWrite(filled(8, k)) { if (k + 1 < count) writes[k + 1].go(rig.writer) }
                }
                val caller = pthread_self()
                writes[0].go(rig.writer)
                assertEquals(INLINE_GATHERS, writes.count { it.completedOn == caller }, "gathers completed on the caller's thread")
                withTimeout(10.seconds) { writes.last().finished.await() }
                assertTrue(writes.all { it.done }, "every write completed")
                rig.drain(count * 8) { i, v -> check(v == (((i % 8) * 31 + i / 8) and 0xFF).toByte()) { "byte $i out of order" } }
            }
        }

    /**
     * A write still queued when its caller gives up is skipped: its bytes are never read or sent, and the writes
     * around it arrive in order. The head write is in the ring (observed, not waited for) when the others queue.
     */
    @Test
    fun aCancelledQueuedWriteSendsNothingAndTheWritesAroundItArriveInOrder() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            SinkRig().use { rig ->
                val head = ProbeWrite(filled(BIG, 1))
                head.go(rig.writer)
                assertEquals(2, head.accesses, "the head write is in the ring: the others queue behind it")
                val doomed = ProbeWrite(filled(1024, 77))
                doomed.go(rig.writer)
                val tail = ProbeWrite(filled(1024, 5))
                tail.go(rig.writer)
                doomed.gaveUp = true
                rig.writer.giveUp(doomed)
                val expectedTail = filled(1024, 5)
                rig.drain(BIG + 1024) { i, v ->
                    val want = if (i < BIG) ((i * 31 + 1) and 0xFF).toByte() else expectedTail[i - BIG]
                    check(v == want) { "byte $i is neither the head's nor the tail's: the cancelled write's bytes were sent" }
                }
                withTimeout(10.seconds) { tail.finished.await() }
                assertEquals(0, doomed.accesses, "a skipped write's bytes are never read")
                assertFalse(doomed.done)
            }
        }

    /**
     * A caller cancelled while its send is parked in the ring (the peer reads nothing) leaves at once and the link stays up:
     * the kernel is asked to end the send, the owner copies the unsent rest into the injected factory's memory, and the message
     * finishes from the copy, whole, ahead of the next write. Waits only on conditions (the ring holds the send), never on time.
     */
    @Test
    fun aCancelledWriteParkedInTheRingFinishesFromACopyAndTheLinkStaysUp() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            var copiesMade = 0
            val counting =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer = BufferFactory.managed().allocate(size, byteOrder).also { copiesMade++ }
                }
            SinkRig(copies = counting).use { rig ->
                val memory = filled(BIG, 1)
                val caller = launch(Dispatchers.Default) { rig.writer.write(memory) }
                withContext(Dispatchers.Default) {
                    while (rig.descriptor.inFlight(SocketDescriptor.Lane.Write) == 0L) yield()
                }
                caller.cancelAndJoin()
                assertTrue(rig.descriptor.isOpen, "a cancel after the message started must not close the link")
                // The caller is gone: its memory is free to reuse. What reaches the peer must still be the whole message.
                for (i in 0 until BIG) memory.set(i, 0.toByte())
                val next = async(Dispatchers.Default) { rig.writer.write(filled(16, 9)) }
                val tail = filled(16, 9)
                rig.drain(BIG + 16) { i, v ->
                    val want = if (i < BIG) ((i * 31 + 1) and 0xFF).toByte() else tail[i - BIG]
                    check(v == want) { "byte $i: half a message, or the caller's reused memory, reached the peer" }
                }
                next.await()
                assertEquals(1, copiesMade, "the unsent rest was copied once, from the injected factory")
            }
        }

    /**
     * As above, with the kernel's other answer to the cancel: a send one of its workers had ends with `-EINTR`. The ring's place is
     * taken by a send that answers it once its caller gave up; what follows goes to the real ring.
     */
    @Test
    fun aCancelledWriteAWorkerHadFinishesFromACopyAndTheLinkStaysUp() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val parked = CompletableDeferred<Unit>()
            val finishing = CompletableDeferred<Unit>()
            val interrupted =
                RingSend { descriptor, fd, first, count, callerGaveUp ->
                    if (parked.complete(Unit)) {
                        withContext(Dispatchers.Default) { while (!callerGaveUp()) yield() }
                        -EINTR
                    } else {
                        finishing.complete(Unit)
                        RingSend.Ring.send(descriptor, fd, first, count, callerGaveUp)
                    }
                }
            SinkRig(interrupted).use { rig ->
                val memory = filled(BIG, 1)
                val caller = launch(Dispatchers.Default) { rig.writer.write(memory) }
                parked.await()
                caller.cancelAndJoin()
                assertTrue(rig.descriptor.isOpen, "a cancel after the message started must not close the link")
                // The peer has read nothing, so the rest of the message can only go by the ring.
                withTimeout(10.seconds) { finishing.await() }
                rig.drain(BIG) { i, v -> check(v == ((i * 31 + 1) and 0xFF).toByte()) { "byte $i is not the message's" } }
            }
        }

    /** The ring may answer a send that it has to be made again, more than once in a row: the message arrives whole, and the link stays up. */
    @Test
    fun aSendTheRingAnswersAgainIsMadeAgainFromTheExactByte() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            for (errno in listOf(EAGAIN, EINTR, ENOBUFS, ENOMEM)) {
                var refusals = 0
                val refusing =
                    RingSend { descriptor, fd, first, count, gaveUp ->
                        if (refusals < 3) {
                            refusals++
                            -errno
                        } else {
                            RingSend.Ring.send(descriptor, fd, first, count, gaveUp)
                        }
                    }
                SinkRig(ringSend = refusing).use { rig ->
                    val write =
                        async(Dispatchers.Default) {
                            try {
                                rig.writer.write(filled(BIG, 5))
                            } catch (failed: Throwable) {
                                rig.descriptor.close() // or the peer would wait for ever for the rest
                                throw failed
                            }
                        }
                    rig.drain(BIG) { i, v -> check(v == ((i * 31 + 5) and 0xFF).toByte()) { "byte $i of the message, errno $errno" } }
                    assertEquals(BIG, write.await())
                    assertTrue(refusals > 0, "the ring was never asked")
                    assertTrue(rig.descriptor.isOpen, "errno $errno ended the link")
                }
            }
        }

    /**
     * A cancel names the send its asker saw. One that comes late finds the next send of the same lane in its place, whose callers want it: that
     * send is made again, and the link and what is queued behind it go on.
     */
    @Test
    fun aSendThatALateCancelEndedIsMadeAgain() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            var cancelled = false
            val hit =
                RingSend { descriptor, fd, first, count, gaveUp ->
                    if (!cancelled) {
                        cancelled = true
                        -ECANCELED
                    } else {
                        RingSend.Ring.send(descriptor, fd, first, count, gaveUp)
                    }
                }
            SinkRig(ringSend = hit).use { rig ->
                val write =
                    async(Dispatchers.Default) {
                        try {
                            rig.writer.write(filled(BIG, 3))
                        } catch (failed: Throwable) {
                            rig.descriptor.close() // or the peer would wait for ever for the rest
                            throw failed
                        }
                    }
                rig.drain(BIG) { i, v -> check(v == ((i * 31 + 3) and 0xFF).toByte()) { "byte $i of the message" } }
                assertEquals(BIG, write.await())
                assertTrue(cancelled, "the ring was never asked")
            }
        }

    /** A read that times out with nothing buffered leaves the stream intact: bytes sent afterwards are not lost. */
    @Test
    fun aReadThatTimedOutLosesNoBytesSentAfterwards() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            withPair { client, peer ->
                assertFailsWithFailure<TransportFailure.Timeout> { client.readBuffer(100.milliseconds) }
                peer.write { writeText("after-the-timeout") }.orThrow()
                val data = client.readBuffer(5.seconds)
                assertEquals(17, data.remaining())
                data.freeIfNeeded()
            }
        }

    /** Bytes buffered when the peer ends are read first, then the end: the direct recv reports EOF as the ring did. */
    @Test
    fun bufferedBytesComeBeforeTheEndOfStream() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            withPair { client, peer ->
                peer.write { writeText("last-words") }.orThrow()
                peer.close()
                client.readBuffer(5.seconds).freeIfNeeded() // the buffered bytes first
                assertFailsWithFailure<TransportFailure.Closed.EndOfStream> { client.readBuffer(5.seconds) }
            }
        }

    /** A reset peer maps as it did through the ring. */
    @Test
    fun aResetPeerEndsTheReadAsAResetOrClose() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val server = engine.listener()
            val accepted = server.bindLoopback()
            val serverSide = CompletableDeferred<TcpConnection>()
            val collection = launch { accepted.collect { serverSide.complete(it) } }
            val raw = connectRawTcpPeer(server.port().number)
            val side = serverSide.await()
            try {
                raw.reset()
                val ended = assertFailsWithFailure<TransportFailure.Closed>("a reset peer ends the read") { side.readBuffer(5.seconds) }
                assertTrue(
                    ended is TransportFailure.Closed.ConnectionReset || ended is TransportFailure.Closed.EndOfStream,
                    "a reset peer: $ended",
                )
            } finally {
                collection.cancel()
                side.close()
                server.close()
            }
        }

    /** A reader that always finds data yields every [DirectReadFairness]'s turn, so a sibling on its thread runs. */
    @Test
    fun aReaderThatAlwaysFindsDataYieldsToItsSiblings() {
        val fairness = DirectReadFairness()
        var yields = 0
        repeat(64 * 5) { if (fairness.yieldDue()) yields++ }
        assertEquals(5, yields, "one yield per 64 direct reads")
        fairness.waited()
        repeat(63) { assertFalse(fairness.yieldDue(), "a read that waited restarts the count") }
    }

    /** The read deadline is the read's own timeout leaf, never the platform's: the ring's cancel is not a kernel `ETIMEDOUT`. */
    @Test
    fun aReadDeadlineIsTheReadTimeoutLeaf() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            withPair { client, _ ->
                assertFailsWithFailure<TransportFailure.Timeout.Read> { client.readBuffer(50.milliseconds) }
            }
        }

    /** The fast path never finds data: the deadline still fires (the ring's timeout), repeatedly. */
    @Test
    fun deadlinesFireWhenTheFastPathNeverFindsData() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            withPair { client, _ ->
                repeat(3) { assertFailsWithFailure<TransportFailure.Timeout> { client.readBuffer(50.milliseconds) } }
            }
        }

    /**
     * The descriptor cannot be closed under a direct send. The write's buffer is read while the send is being set up
     * (inside the guard); a hook there closes the descriptor, as a racing `close()` would. The number must stay
     * valid until the send is done, and be closed once it is: a send naming a freed number would hit another socket.
     */
    @Test
    fun aCloseDuringADirectSendWaitsForTheSendToLeave() {
        val fds = IntArray(2)
        fds.usePinned { assertEquals(0, socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0))) }
        val mine = fds[0]
        val theirs = fds[1]
        val descriptor = SocketDescriptor()
        descriptor.adopt(mine)
        var fdOpenWhileClosing = false
        val memory = filled(100, 3)
        val write =
            object : PendingWrite() {
                override val buffer: ReadBuffer
                    get() {
                        if (live && !hooked) {
                            hooked = true
                            descriptor.close()
                            fdOpenWhileClosing = fcntl(mine, F_GETFD) != -1
                        }
                        return memory
                    }
                var hooked = false
                var live = false
                var done = false
                var failure: Throwable? = null

                override fun written() {
                    done = true
                }

                override fun failed(cause: Throwable) {
                    failure = cause
                }
            }
        lateinit var writer: PackingWriter
        val sink = IoUringGatherSink(descriptor) { descriptor.close() }
        writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
        sink.writer = writer
        write.arm()
        write.live = true // the hook fires inside the send, not in arm()
        writer.submit(write)
        assertTrue(fdOpenWhileClosing, "close() freed the descriptor while a send was using it")
        assertTrue(write.done, "the send that held the descriptor completed: ${write.failure}")
        assertEquals(-1, fcntl(mine, F_GETFD), "the descriptor is closed once the send left")
        val received = ByteArray(100)
        val n = received.usePinned { recv(theirs, it.addressOf(0), 100.convert(), 0).toInt() }
        assertEquals(100, n)
        platform.posix.close(theirs)
    }

    /** A gather after the descriptor closed fails its writes once, with a close, and sends nothing. */
    @Test
    fun aGatherOnAClosedDescriptorFailsOnce() {
        val fds = IntArray(2)
        fds.usePinned { assertEquals(0, socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0))) }
        val descriptor = SocketDescriptor()
        descriptor.adopt(fds[0])
        descriptor.close()
        var failures = 0
        val memory = filled(10, 1)
        val write =
            object : PendingWrite() {
                override val buffer: ReadBuffer get() = memory

                override fun written() = error("nothing was sent")

                override fun failed(cause: Throwable) {
                    failures++
                    assertTrue((cause is TransportException && cause.failure is TransportFailure.Closed))
                }
            }
        val sink = IoUringGatherSink(descriptor) {}
        val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
        sink.writer = writer
        write.arm()
        writer.submit(write)
        assertEquals(1, failures)
        platform.posix.close(fds[1])
    }

    private companion object {
        const val BIG = 1024 * 1024
    }

    /**
     * A reader that always finds data yields, and yields BEFORE its recv: its sibling on the same thread runs at the
     * yield and cancels it, and the bytes it did not yet take are still in the socket, in order, for the next read.
     * A yield after the recv would drop the bytes it holds; no yield would let the reader finish first.
     */
    @Test
    fun aReaderCancelledAtItsYieldHasTakenNothingItDoesNotReturn() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            // A read's room is asked for as 1 to 2 KiB, and is 4 where the pool has nothing smaller: 256 reads at least, some yields' worth.
            val total = 1024 * 1024
            withPair(
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(5.seconds)
                    .withIo(IoTuning.Default.withReadBufferSize(1024.bytes)),
            ) { client, peer ->
                val sending =
                    launch(Dispatchers.Default) {
                        val data = BufferFactory.Default.allocate(total.bytes)
                        for (i in 0 until total) data.writeByte((i % 251).toByte())
                        data.resetForRead()
                        peer.writeFully(data, 30.seconds)
                        data.freeIfNeeded()
                    }
                val oneThread = Dispatchers.Default.limitedParallelism(1)
                var consumed = 0
                val reader =
                    launch(oneThread) {
                        while (consumed < total) {
                            val b = client.readBuffer(5.seconds)
                            try {
                                while (b.remaining() > 0) {
                                    check(b.readByte() == (consumed % 251).toByte()) { "byte $consumed" }
                                    consumed++
                                }
                            } finally {
                                b.freeIfNeeded()
                            }
                        }
                    }
                launch(oneThread) {
                    // Runs only when the reader gives up the thread; cancels once it has taken some bytes.
                    while (consumed == 0) yield()
                    reader.cancel()
                }
                reader.join()
                assertTrue(consumed in 1 until total, "the reader yielded before finishing: it took $consumed of $total")
                while (consumed < total) {
                    val b = client.readBuffer(5.seconds)
                    try {
                        while (b.remaining() > 0) {
                            check(b.readByte() == (consumed % 251).toByte()) { "bytes lost at the yield: byte $consumed" }
                            consumed++
                        }
                    } finally {
                        b.freeIfNeeded()
                    }
                }
                sending.join()
            }
        }
}

/** A write the test observes: counts the sink's reads of its buffer (once its owner armed it) and says when it ended. */
private class ProbeWrite(
    private val memory: ReadBuffer,
    private val onFirstRead: () -> Unit = {},
) : PendingWrite() {
    var accesses = 0
    var gaveUp = false
    var done = false
    var completedOn: ULong? = null
    val finished = CompletableDeferred<Unit>()
    private var live = false

    override val buffer: ReadBuffer
        get() {
            if (live && ++accesses == 1) onFirstRead()
            return memory
        }

    override val callerGaveUp: Boolean get() = gaveUp

    fun go(writer: PackingWriter) {
        arm()
        live = true
        writer.submit(this)
    }

    override fun written() {
        completedOn = pthread_self()
        done = true
        finished.complete(Unit)
    }

    override fun failed(cause: Throwable) {
        finished.completeExceptionally(cause)
    }
}

/** A sink and writer over one end of a non-blocking `socketpair`; [drain] reads the other end. */
private class SinkRig(
    ringSend: RingSend = RingSend.Ring,
    copies: BufferFactory = BufferFactory.managed(),
) : AutoCloseable {
    private val theirs: Int
    val descriptor = SocketDescriptor()
    val writer: PackingWriter

    init {
        val fds = IntArray(2)
        fds.usePinned { check(socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) == 0) }
        setNonBlocking(fds[0])
        theirs = fds[1]
        descriptor.adopt(fds[0])
        val sink = IoUringGatherSink(descriptor, ringSend, copies) { descriptor.close() }
        writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
        sink.writer = writer
    }

    /** Reads exactly [size] bytes from the peer end (blocking, off the test thread), handing each to [onByte]. */
    suspend fun drain(
        size: Int,
        onByte: (index: Int, value: Byte) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val chunk = ByteArray(64 * 1024)
        var got = 0
        while (got < size) {
            val n = chunk.usePinned { recv(theirs, it.addressOf(0), minOf(chunk.size, size - got).convert(), 0).toInt() }
            check(n > 0) { "the stream ended after $got of $size bytes" }
            for (k in 0 until n) onByte(got + k, chunk[k])
            got += n
        }
    }

    override fun close() {
        descriptor.close()
        platform.posix.close(theirs)
    }
}

internal class EpollDirectTcpTests : LinuxDirectTcpContract(LinuxEngine.Epoll)

internal class LinuxDirectTcpTests : LinuxDirectTcpContract(LinuxEngine.Ring)
