@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.streamTransport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.withContext
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What one read of a sans-io machine on a QUIC stream costs ([streamTransport]): how often the pump's own dispatcher ran
 * for it, whether the machine sees the very memory quiche wrote to (a read that is copied again shows it another), and
 * the bytes allocated on every thread that took part.
 */
class StreamTransportAllocationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)
    private val callers = CountingDispatcher()

    @AfterTest
    fun close() {
        callers.close()
        loops.close()
    }

    @Test
    fun anEchoBetweenAMachineAndItsPeer() =
        measured { port ->
            val rows = rounds(port) { Echoes(ECHO_WARM_UP, ECHOES) }
            rows.report("echo 64 B")
            rows.getValue(Way.InsideTheConnection).gate(ECHO_BYTES_GATE)
        }

    @Test
    fun aDownloadIntoAMachine() =
        measured { port ->
            val rows = rounds(port) { Download(CHUNK.toLong() * CHUNKS) }
            rows.report("64 MiB one way")
            rows.getValue(Way.InsideTheConnection).gate(DOWNLOAD_BYTES_GATE)
        }

    /** How the transport's stream reaches quiche. */
    private enum class Way {
        /** Over the calls any app makes: a stream whose connection makes no link of its own. */
        ThroughTheCalls,
        InsideTheConnection,
    }

    /** Both ways in turn, so what else the machine does meets both. */
    private suspend fun rounds(
        port: Int,
        machine: () -> Measured,
    ): Map<Way, List<Row>> {
        val rows = Way.entries.associateWith { ArrayList<Row>() }
        repeat(ROUNDS) { Way.entries.forEach { way -> rows.getValue(way) += run(port, way, machine()) } }
        return rows
    }

    private suspend fun run(
        port: Int,
        way: Way,
        machine: Measured,
    ): Row {
        val wrote = WrittenTo(platformQuicheApi())
        machine.wrote = wrote
        machine.callers = callers
        val client = connectCore(realClock, port, loops = loops, factory = BufferPool.io, api = wrote)
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = machine

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )
        val connection = client.connection.public()
        val used =
            when (way) {
                Way.ThroughTheCalls -> CallsOnly(connection)
                Way.InsideTheConnection -> connection
            }
        withContext(callers) { session.runOn(used.streamTransport()) }
        client.connection.close(QuicError.NoError)
        return machine.row()
    }

    /** [inner], whose streams make no link of their own. */
    private class CallsOnly(
        private val inner: QuicConnection,
    ) : QuicConnection by inner {
        override suspend fun open(wait: Deadline): StreamOpen<QuicStream> =
            when (val opened = inner.open(wait)) {
                is StreamOpen.Opened -> StreamOpen.Opened(object : QuicStream by opened.stream {})
                is StreamNotOpened -> opened
            }
    }

    /** What one run measured, per operation or per read. */
    private class Row(
        val ops: Long,
        val hops: Double,
        val copied: Double,
        val allocated: Double,
        val nanos: Double,
        val bytesPerOp: Double,
        /** What else moved inside the window (compilations, class loading, collections, bytes by thread): shown when a gate fails. */
        val window: String,
    )

    private fun Map<Way, List<Row>>.report(what: String) =
        forEach { (way, rows) ->
            println(
                "[stream transport] %s, %s: %.2f pump dispatches/op, %.2f reads copied again, %s B allocated/op, %s us/op, %.0f B/op"
                    .format(
                        what,
                        way,
                        rows.map { it.hops }.average(),
                        rows.map { it.copied }.average(),
                        rows.joinToString("/") { "%.0f".format(it.allocated) },
                        rows.joinToString("/") { "%.1f".format(it.nanos / 1_000) },
                        rows.map { it.bytesPerOp }.average(),
                    ),
            )
        }

    /**
     * The rounds of one way: the pump and the copies are gated in every round, the bytes by the smallest. A cost on every
     * operation shows in every round; a one-time charge (a lump of memory taken once) shows in one. A round above the smallest
     * by more than [LUMP_BYTES] in all is printed with its window and does not fail.
     */
    private fun List<Row>.gate(mostBytes: Double) {
        forEach {
            assertTrue(it.hops < 0.01, "the pump left its connection: ${it.hops} dispatches an operation")
            assertEquals(0.0, it.copied, "every read is where quiche wrote it")
        }
        val smallest = minBy { it.allocated }
        forEach {
            val lump = (it.allocated - smallest.allocated) * it.ops
            if (lump > LUMP_BYTES) {
                println(
                    "[stream transport] LUMP: a round took ${lump.toLong()} B more than the smallest round " +
                        "(${it.allocated} against ${smallest.allocated} B an operation); its window: ${it.window}",
                )
            }
        }
        assertTrue(
            smallest.allocated <= mostBytes,
            "the smallest of $size rounds: ${smallest.allocated} B allocated an operation, at most $mostBytes\nthe window: ${smallest.window}",
        )
    }

    /** A machine that measures itself once it is warm. */
    private abstract class Measured : Machine {
        lateinit var wrote: WrittenTo
        lateinit var callers: CountingDispatcher
        private var offers = 0L
        private var copied = 0L
        private var bytes = 0L
        private var from = Marks(0, 0)
        private var until = Marks(0, 0)
        private var threads = emptyList<Long>()
        private var mark = AllocationWindows.totalMarkOn()
        private var allocated = 0L
        private var names = emptyList<String>()
        private var inside = Inside.now()
        private var window = ""

        /** The operations counted in [Row.ops]. */
        protected abstract fun ops(): Long

        protected fun begin() {
            offers = 0
            copied = 0
            bytes = 0
            threads = threads()
            val byId = Thread.getAllStackTraces().keys.associate { it.id to it.name }
            names = threads.map { byId[it] ?: "?" }
            mark = AllocationWindows.totalMarkOn(*threads.toLongArray())
            inside = Inside.now()
            from = now()
        }

        protected fun end() {
            until = now()
            val byThread = threads.indices.map { mark.bytesSince(it) }
            allocated = byThread.sum()
            window =
                Inside.now().since(inside) +
                "; bytes by thread: " + names.zip(byThread).joinToString { (name, bytes) -> "$name $bytes" }
            check(
                threads().toSet() == threads.toSet(),
            ) { "a thread of the client came or went inside the run: its bytes are not in the total" }
        }

        private fun now() = Marks(System.nanoTime(), callers.ran.get())

        /** The threads of the client: its loop, its handler lanes and the pump's. */
        private fun threads(): List<Long> =
            Thread
                .getAllStackTraces()
                .keys
                .filter { it.name.startsWith(LOOP_THREAD) || it.name.startsWith(CALLERS) }
                .map { it.id }

        /** An offer of [seen]: counted as copied again unless quiche's last read wrote where the machine reads. */
        protected fun offered(seen: ReadBuffer) {
            offers++
            bytes += seen.remaining()
            val at = seen.nativeMemoryAccess!!.nativeAddress.toLong() + seen.position()
            if (!wrote.holds(at)) copied++
        }

        fun row(): Row {
            val n = ops().toDouble()
            return Row(
                ops(),
                (until.ran - from.ran) / n,
                copied.toDouble() / offers,
                allocated / n,
                (until.at - from.at) / n,
                bytes / n,
                window,
            )
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    /**
     * What the JVM did during a window: milliseconds spent compiling (one that ends inside it is the late-compiled code that a
     * one-time charge of a few hundred KB points at), classes loaded, collections.
     */
    private class Inside(
        val compileMillis: Long,
        val classes: Long,
        val collections: Long,
    ) {
        fun since(start: Inside) =
            "compiling ${compileMillis - start.compileMillis} ms, ${classes - start.classes} classes loaded, " +
                "${collections - start.collections} collections"

        companion object {
            fun now() =
                Inside(
                    ManagementFactory.getCompilationMXBean()?.totalCompilationTime ?: -1,
                    ManagementFactory.getClassLoadingMXBean().totalLoadedClassCount,
                    ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) },
                )
        }
    }

    private class Marks(
        val at: Long,
        val ran: Long,
    )

    /** Sends 64 B, and again each time they came back. */
    private class Echoes(
        private val warmUp: Int,
        private val measured: Int,
    ) : Measured() {
        private var owed = true
        private var got = 0
        private var echoes = 0
        private var finish = false

        override fun ops() = measured.toLong()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            if (b.remaining() > 0) offered(b)
            got += b.remaining()
            b.position(b.limit())
            if (got >= ECHO) {
                got -= ECHO
                echoes++
                if (echoes == warmUp) begin()
                if (echoes == warmUp + measured) {
                    end()
                    finish = true
                } else {
                    owed = true
                }
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (owed) {
                owed = false
                val into = out.buffer()
                repeat(ECHO / 8) { into.writeLong(it.toLong()) }
            }
            if (finish) {
                finish = false
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }
    }

    /** Asks for the download with one byte, and drops what comes; the first quarter warms up. */
    private class Download(
        private val total: Long,
    ) : Measured() {
        private var asked = false
        private var seen = 0L
        private var reads = 0L
        private var measuring = false

        override fun ops() = reads

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            if (b.remaining() > 0) {
                offered(b)
                reads++
            }
            seen += b.remaining()
            b.position(b.limit())
            if (!measuring && seen >= total / 4) {
                measuring = true
                reads = 0
                begin()
            }
            if (mark == Mark.Finished) end()
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (!asked) {
                asked = true
                out.buffer().writeByte(DOWNLOAD)
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }
    }

    /** Where quiche's last read of a stream wrote. */
    private class WrittenTo(
        private val quiche: QuicheApi,
    ) : QuicheApi by quiche {
        @Volatile private var from = 0L

        @Volatile private var until = 0L

        fun holds(address: Long) = address in from until until

        override fun connStreamRecvStep(
            conn: QuicheConn,
            stream: QuicStreamId,
            address: Long,
            length: Int,
        ): StreamRecvStep {
            val step = quiche.connStreamRecvStep(conn, stream, address, length)
            val read = step.fold(more = { it }, last = { it }, nothingYet = { 0 }, gone = { 0 }, reset = { 0 }, error = { 0 })
            if (read > 0) {
                from = address
                until = address + read
            }
            return step
        }
    }

    /** One thread that counts what is dispatched to it. */
    private class CountingDispatcher : CoroutineDispatcher() {
        val ran = AtomicLong()
        private val thread = Executors.newSingleThreadExecutor { Thread(it, CALLERS).apply { isDaemon = true } }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            ran.incrementAndGet()
            thread.execute(block)
        }

        fun close() = thread.shutdown()
    }

    private fun measured(body: suspend (Int) -> Unit) =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(StreamTransportAllocationTests::class) {
                    withCoreServer(realClock, onConnection = { serve(it) }) { server -> body(server.port) }
                }
            }
        }

    /** A stream whose first read is the single byte [DOWNLOAD] gets [CHUNKS] chunks back; any other is echoed until its FIN. */
    private suspend fun serve(connection: CoreConnection) {
        val chunk = payloadOf(CHUNK)
        connection.acceptEachStream { stream ->
            while (true) {
                val next = stream.read(10.seconds).bufferOrNull() as? ReadBuffer ?: break
                if (next.remaining() == 1 && next.get(next.position()) == DOWNLOAD) {
                    repeat(CHUNKS) {
                        chunk.position(0)
                        stream.writeFully(chunk, 10.seconds)
                    }
                } else {
                    stream.writeFully(next, 10.seconds)
                }
                next.freeIfNeeded()
            }
            stream.close()
        }
        chunk.freeIfNeeded()
    }

    private companion object {
        const val CALLERS = "stream-transport-callers"
        const val DOWNLOAD: Byte = 'D'.code.toByte()
        const val ECHO = 64
        const val ECHO_WARM_UP = 5_000
        const val ECHOES = 20_000
        const val CHUNK = 16 * 1024
        const val CHUNKS = 4 * 1024
        const val ROUNDS = 3
        const val LUMP_BYTES = 256 * 1024
        const val ECHO_BYTES_GATE = 760.0
        const val DOWNLOAD_BYTES_GATE = 390.0

        fun payloadOf(size: Int) =
            BufferPool.io.allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
