package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Clocks
import com.ditchoom.io.decode.DecodeDemotions
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.outcome.End
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HandedOnceWork
import com.ditchoom.quic.quiche.core.conn.HeldEnd
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldStream
import com.ditchoom.quic.quiche.core.conn.Rested
import com.ditchoom.quic.quiche.core.conn.RestedRun
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.HeldFor
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A stream's receiver on its handler lane while the loop reads on, over the real [StreamInbox] and stream table: bytes come, the peer ends the
 * stream or the connection ends, and room for a reply is made. In every order one call is out at a time, the receiver hears the end once and
 * after every byte, its seat is given back once, and a stream that ended both ways holds no entry of the table.
 *
 * [ParksAgainModel] is the control: an inbox whose read-again work makes it the stream's reader whatever call is out. It must fail.
 */
abstract class StreamInboxModel {
    /** The loop. */
    abstract fun arrive(last: Boolean)

    abstract fun work()

    abstract fun connectionEnds()

    /** The lane: whether a call waited. */
    abstract fun call(): Boolean

    /** What is wrong once nothing is left to do, or nothing. */
    abstract fun wrong(): String

    @Operation(nonParallelGroup = "loop")
    fun bytesCome() = arrive(last = false)

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun thePeerEnds() = arrive(last = true)

    @Operation(nonParallelGroup = "loop")
    fun theLoopWorks() = work()

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun theConnectionEnds() = connectionEnds()

    @Operation(nonParallelGroup = "lane")
    fun theLaneCalls() = call().let { }

    @Validate
    fun theStreamIsOver() {
        repeat(ROUNDS) {
            while (call()) Unit
            work()
        }
        val found = wrong()
        check(found.isEmpty()) { found }
    }

    private companion object {
        const val ROUNDS = 6
    }
}

class RealStreamInboxModel : StreamInboxModel() {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, DRAINS, EarlyCopy.Off, SendBook())
    private val works = WorkInbox<ConnWork, ConnEnd>()
    private val calls = ConcurrentLinkedQueue<Runnable>()
    private val wrong = ConcurrentLinkedQueue<String>()
    private val left = AtomicInteger()
    private val inCall = AtomicInteger()
    private val got = AtomicInteger()
    private val ends = AtomicInteger()
    private var came = 0
    private var over = false

    private val idle = IdleRead()

    /** What the connection's end found unread in quiche, finished by the peer or not: written by the end before it tells the stream. */
    private var held = HeldStream(RestedRun(), HeldEnd.Open, MEMORY, HeldFor.Receiver)

    private val host =
        object : InboxHost {
            override fun lentBytes() = LentBytes(idle, MEMORY)

            override val clocks: Clocks = CLOCKS
            override val decodePolicy: DecodePolicy = DecodePolicy.Measured
            override val decodePlacement = DecodeDemotions()

            override fun overranOnLoop(): String = "model"

            override fun overranSession(): String = "model"

            override val counts = ConnCounts()

            override fun handToLoop(work: ConnWork) =
                when (val pushed = works.push(work)) {
                    is Shut -> work.gone(pushed.end)
                    is Pushed.Open -> Unit
                }

            override fun stopReading(
                stream: QuicStreamId,
                code: QuicAppErrorCode,
                why: AbortWhy,
            ) = wrong.add("a receiver that did not throw stopped its stream").let { }

            override fun receiverLeft(stream: QuicStreamId) = left.incrementAndGet().let { }

            override fun behind(
                stream: QuicStreamId,
                kept: RestedRun,
            ) = held.behind(kept)

            override fun over(stream: QuicStreamId): HeldOver = held.over()
        }

    private val lane =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) = calls.add(block).let { }
        }

    private val receiver =
        object : QuicStreamReceiver {
            override fun onBytes(bytes: ReadBuffer) =
                alone {
                    if (ends.get() != 0) wrong.add("bytes after the end")
                    got.addAndGet(bytes.remaining())
                    bytes.position(bytes.limit())
                }

            override fun onEnd(end: End) =
                alone {
                    ends.incrementAndGet()
                    if (got.get() != came) wrong.add("the end after ${got.get()} of $came bytes")
                }
        }

    private inline fun alone(call: () -> Unit) {
        if (inCall.getAndIncrement() != 0) wrong.add("two calls at a time")
        call()
        inCall.decrementAndGet()
    }

    private val inbox = StreamInbox(host, STREAM, lane, receiver, QuicAppErrorCode(1L), NoRoomSource)

    init {
        table.entry(STREAM).park(inbox, Awaits.Reply)
    }

    override fun arrive(last: Boolean) {
        if (over) return
        over = last
        came += BYTES
        api.streamRecvSteps.addLast(StreamRecvStep.data(BYTES, last))
        table.entryOf(STREAM).wakeReader(table)
    }

    override fun work() {
        works.drain {
            if (it is HandedOnceWork) it.begins()
            it.runsOn(table)
        }
    }

    override fun connectionEnds() {
        if (!over) {
            // quiche still held bytes no look had read, and the peer's FIN.
            came += BYTES
            val rest = MEMORY.allocate(BYTES.bytes)
            held = HeldStream(RestedRun().also { it.add(Rested.of(rest, 0, BYTES)) }, HeldEnd.Finished, MEMORY, HeldFor.Receiver)
            rest.freeNativeMemory()
        }
        over = true
        works.shut(ConnEnd.Released) { it.gone(ConnEnd.Released) }
        table.endAll(ConnEnd.Released)
    }

    override fun call(): Boolean {
        val next = calls.poll() ?: return false
        next.run()
        return true
    }

    override fun wrong(): String {
        if (!over) return wrong.joinToString().also { idle.close() }
        table.sendEnded(STREAM, Side.Finished)
        if (ends.get() != 1) wrong.add("the end was told ${ends.get()} times")
        if (left.get() != 1) wrong.add("the seat was given back ${left.get()} times")
        if (table.entryOf(STREAM).reader === inbox) wrong.add("a stream that is over keeps its reader")
        idle.close()
        return wrong.joinToString()
    }

    private companion object {
        val STREAM = QuicStreamId(0L)
        const val BYTES = 8
        val DRAINS = testLoopMemory().drains
        val CLOCKS = HandClock().clocks()

        // Not the process's own: its bank of idle buffers is a scan longer than the loops a model may have.
        val MEMORY: BufferFactory = BufferFactory.deterministic()
    }
}

/** The stream's reader and its calls, each a word. */
class ParksAgainModel : StreamInboxModel() {
    private val out = AtomicInteger()
    private val waiting = AtomicInteger()
    private val again = AtomicInteger()
    private var reads = true
    private var over = false

    override fun arrive(last: Boolean) {
        if (over) return
        over = last
        look()
    }

    private fun look() {
        reads = true
        if (!out.compareAndSet(0, 1)) return
        if (over) reads = false
        waiting.set(1)
    }

    override fun work() {
        if (again.getAndSet(0) == 1 && !(over && out.get() == 0)) look()
    }

    override fun connectionEnds() = Unit

    override fun call(): Boolean {
        val last = over
        if (!waiting.compareAndSet(1, 0)) return false
        if (last) return true
        out.set(0)
        again.set(1)
        return true
    }

    override fun wrong(): String = if (over && reads && out.get() == 1) "a stream that is over keeps its reader" else ""
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            parallel {
                thread {
                    actor(StreamInboxModel::bytesCome)
                    actor(StreamInboxModel::thePeerEnds)
                    actor(StreamInboxModel::theLoopWorks)
                }
                thread {
                    actor(StreamInboxModel::theLaneCalls)
                    actor(StreamInboxModel::theLaneCalls)
                }
            }
        }

class StreamInboxLincheckTest {
    @Test
    fun aStreamThatIsOverHasToldItsReceiverOnceAndHasNoReader() = options().check(RealStreamInboxModel::class.java)

    @Test
    fun theConnectionsEndIsToldOnceBesideACall() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .addCustomScenario {
                parallel {
                    thread {
                        actor(StreamInboxModel::bytesCome)
                        actor(StreamInboxModel::theLoopWorks)
                        actor(StreamInboxModel::theConnectionEnds)
                    }
                    thread {
                        actor(StreamInboxModel::theLaneCalls)
                        actor(StreamInboxModel::theLaneCalls)
                    }
                }
            }.check(RealStreamInboxModel::class.java)
}

class ParksAgainLincheckTest {
    @Test
    fun aReadAgainWorkThatAlwaysParksIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ParksAgainModel::class.java) }
        assertContains(found.stackTraceToString(), "a stream that is over keeps its reader")
    }
}
