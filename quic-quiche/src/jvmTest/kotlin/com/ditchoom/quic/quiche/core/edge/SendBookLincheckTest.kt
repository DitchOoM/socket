package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.UndeliveredStreams
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.Linger
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.Endings
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A sending call against a graceful close and against the connection's end, over the real [StreamOutbox], [OutboxFeed], [StreamTable],
 * [ConnLife] and [SendBook]. The audit: a close that says everything was delivered came after quiche had every byte a write was told is
 * taken, a close that waits is always served again, and after the end each such byte is quiche's or in the report, also in one read while a write or a reset
 * is still at work.
 */
abstract class SendBookModel(
    private val looks: Looks,
) {
    /** When a call looks at the close point: [First] is the control, a call that is in the book only after it looked. */
    enum class Looks { InTheBook, First }

    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val book = SendBook()
    private val table = StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, DRAINS, EarlyCopy.Off, book)
    private val life =
        ConnLife(q, Linger(BufferPool.io, ConnCounts()), GRACEFUL, BufferPool.io, testDriverActions()) {
            ConnEnd.IdleTimeout(LocalStall.Unsupported)
        }
    private val handed = ConcurrentLinkedQueue<ConnWork>()
    private val broken = ConcurrentLinkedQueue<String>()
    private val taken = AtomicInteger()

    @Volatile private var over = false

    private inner class Host : OutboxHost {
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory = ONE_CHUNK
        override val book = this@SendBookModel.book

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun closePoint(): ClosePoint {
            // The control: what the call saw is from before it was in the book.
            if (looks == Looks.First) return seen
            return now()
        }

        @Volatile var seen: ClosePoint = ClosePoint.Before

        fun now(): ClosePoint = if (life.view() is Life.Closing) ClosePoint.Past(END) else ClosePoint.Before

        override fun handToLoop(work: ConnWork) {
            handed.add(work)
            if (over) while (true) handed.poll()?.gone(END) ?: break
        }
    }

    private val host = Host()
    private val outbox = StreamOutbox(host, STREAM, SenderGate(HandClock().clocks()))

    init {
        table.entry(STREAM)
    }

    @Operation(nonParallelGroup = "sender")
    fun write() {
        if (looks == Looks.First) host.seen = host.now()
        if (outbox.queue(ONE_BYTE, 0, WriteEnd.More) === Queued.All) taken.incrementAndGet()
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun close() {
        if (life.view() is Life.Running) life.close(GRACEFUL, END, Nanos(0L), table::closePoint)
        serve()
    }

    @Operation(nonParallelGroup = "loop")
    fun serve() {
        if (over) return
        while (true) {
            val feed = handed.poll() ?: break
            outbox.fed()
            (feed as OutboxFeed).drainAndPark(table)
        }
        life.flushStep(Nanos(1L), table::holdsWritten)
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun end() {
        if (over) return
        life.end(END)
        over = true
        while (true) handed.poll()?.gone(END) ?: break
        table.endAll(END)
    }

    /** The application resets the stream from a thread of its own. */
    @Operation(nonParallelGroup = "resetter", runOnce = true)
    fun reset() = outbox.resetHere()

    /** The report of the ended connection, read while a write or a reset may still be at work: nothing a write was told before is missing. */
    @Operation(nonParallelGroup = "loop")
    fun report() {
        if (!over) return
        val told = taken.get().toLong()
        // The real report waits for these few steps of another thread, which a model step cannot.
        if (book.endings() == Endings.UnderWay) return
        val listed = UndeliveredStreams.of(table).list().sumOf { it.written - it.acked }
        if (outbox.headAt() + listed < told) broken.add("a report lists $listed of $told bytes taken, ${outbox.headAt()} went")
    }

    @Validate
    fun validate() {
        val told = taken.get().toLong()
        val waited = life.view()
        if (waited is Life.Flushing && !over) {
            if (handed.isEmpty() && !table.holdsWritten()) broken.add("the close waits, and nobody will serve it")
            serve()
        }
        val now = life.view()
        if (now is Life.Handed && now.outcome === CloseOutcome.Drained && outbox.headAt() < told) {
            broken.add("drained with ${outbox.headAt()} of $told bytes")
        }
        if (!over) {
            serve()
            if (life.view() is Life.Flushing) broken.add("the close goes on with nothing to deliver")
        }
        end()
        val lost = UndeliveredStreams.of(table).list().sumOf { it.written - it.acked }
        if (outbox.headAt() + lost < told) broken.add("$told bytes taken, ${outbox.headAt()} went and $lost are reported")
        check(broken.isEmpty()) { broken.joinToString() }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .sequentialSpecification(SendBookSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(SendBookModel::write)
                        actor(SendBookModel::write)
                    }
                    thread {
                        actor(SendBookModel::close)
                        actor(SendBookModel::serve)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(SendBookModel::write)
                        actor(SendBookModel::write)
                    }
                    thread {
                        actor(SendBookModel::serve)
                        actor(SendBookModel::end)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(SendBookModel::write) }
                    thread {
                        actor(SendBookModel::close)
                        actor(SendBookModel::end)
                    }
                }
            }.addCustomScenario {
                initial { actor(SendBookModel::write) }
                parallel {
                    thread { actor(SendBookModel::write) }
                    thread {
                        actor(SendBookModel::end)
                        actor(SendBookModel::report)
                    }
                }
            }.addCustomScenario {
                initial { actor(SendBookModel::write) }
                parallel {
                    thread { actor(SendBookModel::reset) }
                    thread {
                        actor(SendBookModel::end)
                        actor(SendBookModel::report)
                    }
                }
            }.addCustomScenario {
                initial { actor(SendBookModel::write) }
                parallel {
                    thread { actor(SendBookModel::write) }
                    thread { actor(SendBookModel::reset) }
                    thread {
                        actor(SendBookModel::serve)
                        actor(SendBookModel::end)
                        actor(SendBookModel::report)
                    }
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(20_000))

    private companion object {
        val STREAM = QuicStreamId(2L)
        val END: ConnEnd = ConnEnd.NoErrorRecorded
        val GRACEFUL = CloseChoice.Graceful(1_000L, DrainUntil.Acknowledged)
        val DRAINS = testLoopMemory().drains

        /** One memory for every run: nothing reads what is in it, and it is never given back. */
        val ONE_BYTE: PlatformBuffer = BufferFactory.deterministic().allocate(1.bytes)
        val ONE_CHUNK = KeptChunk(BufferFactory.deterministic())
    }
}

/** Gives the same chunk again and again. */
private class KeptChunk(
    inner: BufferFactory,
) : BufferFactory by inner {
    private val chunk = Kept(inner.allocate(OUTBOX_FIRST_COPY_CHUNK.bytes))

    override fun allocate(
        size: com.ditchoom.buffer.ByteCount,
        byteOrder: com.ditchoom.buffer.ByteOrder,
    ): PlatformBuffer = chunk

    @OptIn(InternalBufferApi::class)
    private class Kept(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() = Unit
    }
}

/** The operations answer nothing; the audit is [SendBookModel.validate]. */
@Suppress("unused")
class SendBookSpec {
    fun write() = Unit

    fun close() = Unit

    fun serve() = Unit

    fun end() = Unit

    fun reset() = Unit

    fun report() = Unit
}

class SendBookLincheckTest : SendBookModel(Looks.InTheBook) {
    @Test
    fun everyByteAWriteWasToldIsTakenIsDeliveredOrReportedWheneverTheConnectionCloses() = options().check(this::class)
}

/** The control: a call that looks at the close point before it is in the book. The model must catch the close that overtakes it. */
class SendBookLooksFirstLincheckTest : SendBookModel(Looks.First) {
    @Test
    fun theModelCatchesACallThatLookedBeforeItWasInTheBook() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}
