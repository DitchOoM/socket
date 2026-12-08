package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.StreamRecvStep
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.testDriverActions
import com.ditchoom.socket.quic.core.stream.EarlyCopy
import com.ditchoom.socket.quic.core.stream.StreamIo
import com.ditchoom.socket.quic.core.stream.StreamTable
import com.ditchoom.socket.quic.core.testing.testLoopMemory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Whether a model's receiver is done with the bytes it was lent when its call returns, or looks at them in the next one. */
internal enum class ReceiverLooks { InItsCall, AtTheLastCallsBytes }

/**
 * The real [StreamInbox] over [ModelMemory] with a quiche that answers each read what the test says: the test plays the
 * loop ([bytes], [end], [late]) and the handler lane ([lane]).
 */
internal class InboxModel(
    private val looks: ReceiverLooks = ReceiverLooks.InItsCall,
    private val takes: Int = ALL,
) : InboxHost {
    val memory = ModelMemory()
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table = StreamTable(q, StreamIo(q, QuicAppErrorCode(0L), testDriverActions()), QuicRole.Client, DRAINS, EarlyCopy.Off)
    private val steps = ConcurrentLinkedQueue<Runnable>()
    private val handed = ConcurrentLinkedQueue<ConnWork>()
    private val ends = AtomicInteger()
    private val left = AtomicInteger()
    private var connection = OPEN

    @Volatile
    private var last: Any = NONE

    private val inbox = StreamInbox(this, QuicStreamId(0L), Lane(), Receiver(), QuicAppErrorCode(1L))

    override val pool: StreamMemory get() = memory

    override fun handToLoop(work: ConnWork) {
        handed += work
    }

    override fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
    ) = Unit

    override fun receiverLeft() {
        left.incrementAndGet()
    }

    // ---- the loop ----

    /** A datagram brought [count] bytes; none when [count] is zero, a wake for nothing. */
    fun bytes(count: Int) {
        if (connection != OPEN) return
        if (count > 0) api.streamRecvSteps.addLast(StreamRecvStep.data(count, false))
        inbox.retry(table)
    }

    /** The connection ended: the stream's parked reader is told. */
    fun end() {
        if (connection != OPEN) return
        connection = ENDED
        inbox.connectionEnded(ConnEnd.Released)
    }

    /** The loop's sweep visits the stream: see [StreamInbox.visit]. */
    fun sweeps() {
        inbox.visit()
    }

    /** What the lane handed the loop runs, or after the end is told of it. */
    fun late() {
        while (true) {
            val work = handed.poll() ?: return
            if (connection == ENDED) work.gone(ConnEnd.Released)
        }
    }

    // ---- the lane ----

    fun lane() {
        steps.poll()?.run()
    }

    /** Runs everything left, after the connection ended: what is wrong, or the empty string. */
    fun wrong(): String {
        while (steps.isNotEmpty()) lane()
        late()
        while (steps.isNotEmpty()) lane()
        sweeps()
        sweeps()
        if (memory.gaveBackTwice() > 0) return "a buffer went back twice"
        if (memory.touchedLate() > 0) return "a buffer was used after it went back"
        if (takes == ALL && memory.out() > 0) return "${memory.out()} buffers are out with every byte taken, after two sweeps"
        end()
        while (steps.isNotEmpty() || handed.isNotEmpty()) {
            late()
            lane()
        }
        if (ends.get() != 1) return "the receiver heard ${ends.get()} ends"
        if (left.get() != 1) return "the receiver left ${left.get()} times"
        return if (memory.out() > 0) "${memory.out()} buffers never went back" else ""
    }

    private inner class Lane : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            steps += block
        }
    }

    private inner class Receiver : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) {
            memory.touched(bytes)
            bytes.position(minOf(bytes.position() + takes, bytes.limit()))
            if (looks == ReceiverLooks.AtTheLastCallsBytes) last = bytes
        }

        override fun onEnd(end: End) {
            if (last !== NONE) memory.touched(last)
            ends.incrementAndGet()
        }
    }

    companion object {
        const val ALL = 1 shl 16
        private const val OPEN = 0
        private const val ENDED = 1
        private val NONE = Any()
        private val DRAINS = testLoopMemory().drains
    }
}
