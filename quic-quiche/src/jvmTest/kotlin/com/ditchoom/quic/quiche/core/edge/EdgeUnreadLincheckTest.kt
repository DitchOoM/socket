package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldEnd
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.HeldStream
import com.ditchoom.quic.quiche.core.conn.RestedRun
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.trace.TraceCapture
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.TestTimeSource

/**
 * A connection ends with a stream's FIN not read yet, while a caller reads it, over the real [EdgeState]. In every order a stream whose end was
 * read is not among those that `unreadAtClose` names, and one that was not read is.
 *
 * [CountedBeforeItIsSaidModel] is the control: what is owed is counted first and said later. It must fail.
 */
abstract class EdgeUnreadModel {
    /** Reads the stream's end when the connection is over; whether it did. */
    protected abstract fun read(): Boolean

    protected abstract fun end()

    protected abstract fun saysUnread(): Boolean

    private val read = AtomicInteger()

    @Operation(runOnce = true)
    fun theConnectionEnds() = end()

    @Operation(runOnce = true)
    fun aCallerReads() {
        if (read()) read.set(1)
    }

    @Validate
    fun whatWasReadIsNotUnread() {
        val wasRead = read.get() == 1
        check(
            saysUnread() != wasRead,
        ) { if (wasRead) "a stream that was read to its end is said to be unread" else "an unread stream is not said" }
    }
}

class RealEdgeUnreadModel : EdgeUnreadModel() {
    private val edge =
        EdgeState(
            BufferFactory.deterministic().allocate(32.bytes),
            TraceCapture.Off,
            TicketHome.NoneCome,
            ChainHome.NotKept,
            watch = EdgeWatch(TestTimeSource()),
        )
    private val held = HeldReads(mapOf(STREAM.id to HeldStream(RestedRun(), HeldEnd.Finished, BufferPool.io)), emptyMap())

    override fun end() = edge.ended(ConnEnd.ByPeerTransport(QuicError.NoError), held, CloseOutcome.NotAsked, HandshakeFate.NotCompleted)

    override fun read(): Boolean = edge.lend(STREAM, 1) is HeldOver.Finished

    override fun saysUnread(): Boolean = edge.unread.value is QuicUnreadAtClose.Unread

    private companion object {
        val STREAM = QuicStreamId(0L)
    }
}

class CountedBeforeItIsSaidModel : EdgeUnreadModel() {
    private val over = AtomicInteger()
    private val owed = AtomicInteger(1)
    private val said = AtomicInteger()

    override fun end() {
        over.set(1)
        val counted = owed.get()
        said.set(counted)
    }

    override fun read(): Boolean {
        if (over.get() == 0 || !owed.compareAndSet(1, 0)) return false
        said.set(0)
        return true
    }

    override fun saysUnread(): Boolean = said.get() == 1
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            parallel {
                thread { actor(EdgeUnreadModel::theConnectionEnds) }
                thread { actor(EdgeUnreadModel::aCallerReads) }
            }
        }

class EdgeUnreadLincheckTest {
    @Test
    fun aStreamReadAsTheConnectionEndedIsNotSaidToBeUnread() = options().check(RealEdgeUnreadModel::class.java)
}

class CountedBeforeItIsSaidLincheckTest {
    @Test
    fun aCountThatIsSaidLaterIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CountedBeforeItIsSaidModel::class.java) }
        assertContains(found.stackTraceToString(), "a stream that was read to its end is said to be unread")
    }
}
