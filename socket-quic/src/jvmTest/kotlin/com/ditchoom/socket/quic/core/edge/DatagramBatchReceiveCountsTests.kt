package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.QuicConnectionStats
import com.ditchoom.socket.quic.QuicDatagramBatch
import com.ditchoom.socket.quic.QuicDatagrams
import com.ditchoom.socket.quic.QuicStatsRead
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.Conn
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Datagrams
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.conn.LEND_WINDOW
import com.ditchoom.socket.quic.core.conn.LoopMemory
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.testing.ALLOCATION_SAMPLE
import com.ditchoom.socket.quic.core.testing.Explanation
import com.ditchoom.socket.quic.core.testing.PerfGates
import com.ditchoom.socket.quic.core.testing.ProcessCpuSampler
import com.ditchoom.socket.quic.core.testing.StallProbe
import com.ditchoom.socket.quic.core.testing.allocationSamples
import com.ditchoom.socket.quic.core.testing.withDescriptorsAbove127
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The public datagram receive under a one-way flood of 1000-byte datagrams over loopback, read at full speed by
 * [receiveEach] on a thread of its own, sent by [DatagramFloodChild] in a JVM of its own: what each batch the reader is
 * lent costs it in bytes allocated, its resumes per datagram, and the drops of quiche's receive queue, by where the
 * reader stood when they were counted.
 *
 * A batch's bytes are bounded, not a datagram's: a receive allocates per batch, and how many datagrams a batch holds is
 * the host's scheduling (12 to 44 measured, the fewest while other builds loaded the host), so bytes per datagram are
 * that cost over a number the receive does not choose. Resumes are bounded per batch for the same reason.
 */
class DatagramBatchReceiveCountsTests {
    @Test
    fun aFullSpeedReaderAllocatesUnder192BytesABatchAndIsResumedOnlyForABatch() =
        flooded(Reader.Each, Sites.Sampled) { flood ->
            report(Reader.Each, flood)
            assertTrue(
                flood.bytesPerBatch() <= MAX_EACH_BYTES_PER_BATCH,
                "reader bytes per batch: ${flood.bytesPerBatch()}; the bound is $MAX_EACH_BYTES_PER_BATCH; " +
                    "the reader's sampled allocations by site:\n${flood.readerSites}",
            )
            assertTrue(
                flood.resumes <= flood.pressure.lends + BOUNDARY_RESUMES,
                "resumes ${flood.resumes} for ${flood.pressure.lends} batches: a resume that was lent nothing",
            )
        }

    /**
     * Drops while the reader is away with its batch, or told and not yet lent, are the host's scheduling, so they are
     * reported and trended; a drop while the reader was parked and not told is the box's, and fails. Every drop is
     * counted where the reader stood.
     */
    @Test
    fun aFullSpeedReaderLosesNoDatagramWhileParkedAndItsDropsAreTrended() =
        flooded(Reader.Each, Sites.NotSampled) { flood ->
            val processes = if (flood.dropped == 0L) "" else "\nprocesses after the flood:\n${ProcessCpuSampler.topNow()}"
            println("[dgram drop] drops ${flood.dropped} of ${flood.received}; ${flood.evidence()}$processes")
            val owner = DatagramBatchReceiveCountsTests::class.java
            PerfGates.record(owner, "full-speed-reader", "receive-queue-drops", flood.dropped.toDouble(), 0.0, "datagrams")
            PerfGates.record(owner, "full-speed-reader", "drops-while-away", flood.pressure.dropsWhileAway.toDouble(), 0.0, "datagrams")
            PerfGates.record(owner, "full-speed-reader", "drops-while-told", flood.pressure.dropsWhileTold.toDouble(), 0.0, "datagrams")
            assertTrue(flood.received > 0, "the flood delivered nothing")
            assertEquals(0L, flood.pressure.dropsWhileParked, "drops while the reader was parked and not told; ${flood.evidence()}")
            assertEquals(
                flood.dropped,
                flood.pressure.run { dropsWhileAway + dropsWhileParked + dropsWhileTold },
                "every drop is counted where the reader stood; ${flood.evidence()}",
            )
        }

    private class Flood(
        val delivered: Long,
        val callerBytes: Long,
        val resumes: Long,
        val received: Long,
        val dropped: Long,
        val longestGapNanos: Long,
        val pressure: Pressure,
        val gcCount: Long,
        val gcMillis: Long,
        val stall: Explanation,
        val readerSites: String,
    ) {
        /** What a dropping run's failure says: how long the reader waited at most, and how hard the queue was pressed. */
        fun evidence() =
            "longest gap between reader runs ${longestGapNanos / 1_000} us; quiche's queue held at most ${pressure.heldHighWater}; " +
                "${pressure.lends} lends, the largest ${pressure.largestLend} of $LEND_WINDOW; drops while away " +
                "${pressure.dropsWhileAway}, while parked ${pressure.dropsWhileParked}, while told ${pressure.dropsWhileTold}; " +
                "GC $gcCount collections, $gcMillis ms; " +
                "longest gap's $stall"

        /** What the reader allocated for each batch it was lent. */
        fun bytesPerBatch() = callerBytes.toDouble() / pressure.lends

        fun datagramsPerBatch() = delivered.toDouble() / pressure.lends

        fun bytesPer() = callerBytes.toDouble() / delivered

        fun resumesPer() = resumes.toDouble() / delivered

        fun resumesPerBatch() = resumes.toDouble() / pressure.lends
    }

    /** Each receive takes one batch, and pays for its own frame and result besides what [receiveEach] pays per batch. */
    @Test
    fun aReaderOfOneBatchAtATimeAllocatesUnder320BytesABatchAndIsResumedOnlyForABatch() =
        flooded(Reader.Once, Sites.Sampled) { flood ->
            report(Reader.Once, flood)
            assertTrue(
                flood.bytesPerBatch() <= MAX_ONCE_BYTES_PER_BATCH,
                "reader bytes per batch: ${flood.bytesPerBatch()}; the bound is $MAX_ONCE_BYTES_PER_BATCH; " +
                    "the reader's sampled allocations by site:\n${flood.readerSites}",
            )
            assertTrue(
                flood.resumes <= flood.pressure.lends + BOUNDARY_RESUMES,
                "resumes ${flood.resumes} for ${flood.pressure.lends} batches: a resume that was lent nothing",
            )
        }

    /** How the flood is read: [QuicDatagrams.receiveEach], or [QuicDatagrams.receive] called again after each batch. */
    private enum class Reader { Each, Once }

    /** Whether a flood samples the reader's allocations, for a failed bound to name by site; sampling costs the reader time. */
    private enum class Sites { Sampled, NotSampled }

    /** The reader's allocations by site over a flood: the sampled bytes of each allocating site, the heaviest first. */
    private sealed interface SiteSampling {
        fun stop(): String

        data object Off : SiteSampling {
            override fun stop() = "  not sampled"
        }

        class On : SiteSampling {
            private val recording =
                jdk.jfr.Recording().apply {
                    enable(ALLOCATION_SAMPLE).with("throttle", "off").withStackTrace()
                    start()
                }

            override fun stop(): String {
                recording.stop()
                val dump = Files.createTempFile("dgram-batch", ".jfr")
                recording.dump(dump)
                recording.close()
                val sites = HashMap<String, Long>()
                allocationSamples(dump) { it == READER_THREAD }.forEach { e ->
                    val frames =
                        e.stackTrace
                            ?.frames
                            .orEmpty()
                            .take(SITE_FRAMES)
                            .joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                    sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
                }
                Files.delete(dump)
                return sites.entries
                    .sortedByDescending { it.value }
                    .take(12)
                    .joinToString("\n") { "  ${it.value} B ${it.key}" }
            }
        }

        companion object {
            fun start(sites: Sites): SiteSampling =
                when (sites) {
                    Sites.Sampled -> On()
                    Sites.NotSampled -> Off
                }
        }
    }

    /** Prints the flood's counts, and trends the resumes per datagram: how many a batch holds is the host's scheduling. */
    private fun report(
        reader: Reader,
        flood: Flood,
    ) {
        println(
            "[dgram batch] %s | caller %.1f B/batch | %.1f datagrams/batch | caller %.2f B/op | resumes %.4f/op %.4f/batch | drops %d of %d"
                .format(
                    reader,
                    flood.bytesPerBatch(),
                    flood.datagramsPerBatch(),
                    flood.bytesPer(),
                    flood.resumesPer(),
                    flood.resumesPerBatch(),
                    flood.dropped,
                    flood.received,
                ),
        )
        PerfGates.record(
            DatagramBatchReceiveCountsTests::class.java,
            "${reader.name.lowercase()}-reader",
            "resumes-per-datagram",
            flood.resumesPer(),
            0.0,
            "resumes/datagram",
        )
    }

    private suspend fun read(
        reader: Reader,
        datagrams: QuicDatagrams,
        delivered: AtomicLong,
    ): DatagramReceive.NotReceived =
        when (reader) {
            Reader.Each -> datagrams.receiveEach { delivered.incrementAndGet() }
            Reader.Once -> {
                val take: (QuicDatagramBatch) -> Unit = { batch -> delivered.addAndGet(batch.size.toLong()) }
                var why: DatagramReceive.NotReceived = DatagramReceive.NotReceived.ReceiverBusy
                var reading = true
                while (reading) {
                    when (val received = datagrams.receive(take)) {
                        is DatagramReceive.Batch -> Unit
                        is DatagramReceive.NotReceived -> {
                            why = received
                            reading = false
                        }
                    }
                }
                why
            }
        }

    /** Floods a reader, then runs [check] on what it cost. */
    private fun flooded(
        reader: Reader,
        sites: Sites,
        check: (Flood) -> Unit,
    ): Unit =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(DatagramBatchReceiveCountsTests::class) {
                    val accepted = Channel<CoreConnection>(Channel.UNLIMITED)
                    withCoreServer(options = ON, onConnection = { accepted.send(it) }) { server ->
                        // The sender is a JVM of its own: the reader under test pays for none of its CPU.
                        FloodSender.start(server.port).use { sender ->
                            sender.await(DatagramFloodChild.READY)
                            val core = withTimeout(10.seconds) { accepted.receive() }
                            val receiving = core.public()
                            val readerThread = ResumeCountingDispatcher(READER_THREAD)
                            val delivered = AtomicLong()
                            val ended = CompletableFuture<Result<DatagramReceive.NotReceived>>()
                            suspend { read(reader, receiving.datagrams, delivered) }
                                .startCoroutine(Continuation(readerThread + Job()) { ended.complete(it) })
                            sender.flood(WARM_UP_MS)
                            settle(delivered)
                            val before = statsOf(core)
                            val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                            val readerId = readerThread.threadId()
                            val bytesFrom = threads.getThreadAllocatedBytes(readerId)
                            val resumesFrom = readerThread.dispatches.get()
                            val deliveredFrom = delivered.get()
                            val pressureFrom = pressureOf(core)
                            val gcFrom = gcTotals()
                            readerThread.resetGap()
                            // The reader's dispatcher queue: resumes the loop handed the reader that it has not yet run.
                            val probe = StallProbe.start(readerThread.thread, StallProbe.Queue.Depth { readerThread.depth })
                            val sampling = SiteSampling.start(sites)
                            sender.flood(FLOOD_MS)
                            settle(delivered)
                            val readerSites = sampling.stop()
                            val recording = probe.stop()
                            val after = statsOf(core)
                            val pressureTo = pressureOf(core)
                            val gcTo = gcTotals()
                            val flood =
                                Flood(
                                    delivered = delivered.get() - deliveredFrom,
                                    callerBytes = threads.getThreadAllocatedBytes(readerId) - bytesFrom,
                                    resumes = readerThread.dispatches.get() - resumesFrom,
                                    received = after.datagramsReceived - before.datagramsReceived,
                                    dropped = after.datagramDrops.receiveQueue - before.datagramDrops.receiveQueue,
                                    longestGapNanos = readerThread.longestGap.get(),
                                    pressure =
                                        Pressure(
                                            heldHighWater = pressureTo.heldHighWater,
                                            largestLend = pressureTo.largestLend,
                                            lends = pressureTo.lends - pressureFrom.lends,
                                            dropsWhileAway = pressureTo.dropsWhileAway - pressureFrom.dropsWhileAway,
                                            dropsWhileParked = pressureTo.dropsWhileParked - pressureFrom.dropsWhileParked,
                                            dropsWhileTold = pressureTo.dropsWhileTold - pressureFrom.dropsWhileTold,
                                        ),
                                    gcCount = gcTo.first - gcFrom.first,
                                    gcMillis = gcTo.second - gcFrom.second,
                                    stall =
                                        readerThread.longestGapEnd.get().let { end ->
                                            recording.explain(end - readerThread.longestGap.get(), end)
                                        },
                                    readerSites = readerSites,
                                )
                            // Closing the child's stdin closes its connection, which ends the reader.
                            sender.close()
                            assertIs<DatagramReceive.NotReceived.Unavailable.ConnectionEnded>(ended.get(10, TimeUnit.SECONDS).getOrThrow())
                            readerThread.close()
                            check(flood)
                        }
                    }
                }
            }
        }

    /** Waits until the reader has delivered all it will: its count holds still for 50 ms. */
    private suspend fun settle(delivered: AtomicLong) {
        var last = -1L
        while (true) {
            delay(50)
            val now = delivered.get()
            if (now == last) return
            last = now
        }
    }

    /** What a connection's receive queue reported of its pressure, read inside it. */
    private class Pressure(
        val heldHighWater: Int,
        val largestLend: Int,
        val lends: Long,
        val dropsWhileAway: Long,
        val dropsWhileParked: Long,
        val dropsWhileTold: Long,
    )

    /** The server connection's receive-queue pressure, read inside it. */
    private suspend fun pressureOf(connection: CoreConnection): Pressure {
        val conn = CONN_FIELD.get(connection) as Conn
        val read = CompletableDeferred<Pressure>()
        conn.submit(
            object : ConnWork() {
                override fun run(inside: Inside) {
                    when (val datagrams = inside.datagrams) {
                        is Datagrams.On ->
                            datagrams.box.pressure.let {
                                read.complete(
                                    Pressure(
                                        it.heldHighWater,
                                        it.largestLend,
                                        it.lends,
                                        it.dropsWhileAway,
                                        it.dropsWhileParked,
                                        it.dropsWhileTold,
                                    ),
                                )
                            }
                        is Datagrams.Off -> read.complete(NO_PRESSURE)
                    }
                }

                override fun gone(end: ConnEnd) {
                    read.complete(NO_PRESSURE)
                }
            },
            CallerPlace.HandToLoop,
        )
        return withTimeout(10.seconds) { read.await() }
    }

    /** Collections and milliseconds collecting, over every collector, so far. */
    private fun gcTotals(): Pair<Long, Long> {
        val collectors = ManagementFactory.getGarbageCollectorMXBeans()
        return collectors.sumOf { maxOf(it.collectionCount, 0L) } to collectors.sumOf { maxOf(it.collectionTime, 0L) }
    }

    private suspend fun statsOf(connection: CoreConnection): QuicConnectionStats = assertIs<QuicStatsRead.Read>(connection.stats()).stats

    private companion object {
        val CONN_FIELD = CoreConnection::class.java.getDeclaredField("conn").apply { isAccessible = true }
        val ON = DatagramFloodChild.OPTIONS
        const val WARM_UP_MS = 500L
        const val FLOOD_MS = 2_500L
        const val READER_THREAD = "dgram-batch-reader"

        /**
         * Frames a sampled site names: deep enough to reach the core's caller of a buffer-library free (run 47509845532's
         * five stopped at `NativeBytes.free`, short of the overflow copy that freed it).
         */
        const val SITE_FRAMES = 8

        val NO_PRESSURE = Pressure(0, 0, 0L, 0L, 0L, 0L)

        /**
         * [QuicDatagrams.receiveEach] measures 120 B a batch with no datagram copied for the reader: its op, answer word,
         * job watch and waiting phase (C1-only too). On CI's loaded lanes the reader also ran copies the loop made while it
         * held the connection, and each past the loop's 64 slots once freed a pool node: 120 to 150 B, 257 in run
         * 47509845532. Slots made on use and kept ([LoopMemory.COPY_CAP]) cost the reader nothing up to the cap. The bound is
         * one 72 B object more.
         */
        const val MAX_EACH_BYTES_PER_BATCH = 192.0

        /**
         * A receive a batch at a time measures 256 B a batch with no datagram copied for the reader:
         * [MAX_EACH_BYTES_PER_BATCH]'s objects, the receive's frame and its result. The bound is one 64 B object more.
         */
        const val MAX_ONCE_BYTES_PER_BATCH = 320.0

        /**
         * The reader is resumed only to be lent a batch, so its resumes are bounded by the batches it was lent, whatever
         * their size: how many datagrams a batch holds is how far the loop's reads ran ahead of the reader's thread (one
         * resume per 12 to 44 datagrams on a quiet host, one per 3.7 on a loaded one, every resume lent a batch). That
         * one resume takes all that is held is [CoreDatagramBatchTests]'. A resume counted on one side of a window's edge
         * and its batch on the other is the slack.
         */
        const val BOUNDARY_RESUMES = 2L
    }
}

/** An [ArrayQueueDispatcher] that counts its dispatches: here, each one is a receive the loop resumed. */
private class ResumeCountingDispatcher(
    private val name: String,
) : CoroutineDispatcher() {
    private val inner = ArrayQueueDispatcher(name)
    val dispatches = AtomicLong()

    /** The longest wait, in nanoseconds, between one run of the reader and the next, since [resetGap]. */
    val longestGap = AtomicLong()

    /** When the [longestGap] ended, as a `System.nanoTime` instant. */
    val longestGapEnd = AtomicLong()
    private val lastRun = AtomicLong()

    /** The reader's thread, and how many resumes wait for it. */
    val thread: Thread get() = inner.thread
    val depth: Int get() = inner.depth

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        dispatches.incrementAndGet()
        inner.dispatch(context) {
            val now = System.nanoTime()
            val last = lastRun.getAndSet(now)
            if (last != 0L && now - last > longestGap.get()) {
                longestGap.set(now - last)
                longestGapEnd.set(now)
            }
            block.run()
        }
    }

    fun resetGap() {
        lastRun.set(0L)
        longestGap.set(0L)
        longestGapEnd.set(0L)
    }

    fun threadId(): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    fun close() = inner.close()
}
