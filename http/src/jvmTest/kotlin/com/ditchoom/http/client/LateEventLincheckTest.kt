@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.outcome.End
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A streamed attempt on the real [Reception], and a lane in the order that once cut the next one: it lets the caller go
 * and only then says again how that attempt ended. The caller, answered or leaving, begins the next attempt meanwhile.
 */
abstract class LateLane {
    private object Never : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    /** An attempt the caller began. */
    class Begun internal constructor(
        internal val reception: Reception,
        internal val turn: Turn,
    )

    private val http =
        httpForTest(
            VirtualTransport(VirtualClock()),
            com.ditchoom.http.Origin
                .Http("example.test"),
            BufferFactory.managed(),
            HttpSettings.Default.withDispatcher(Never),
            Pool.NoPause,
        )
    private val ex = http.begin(Route(Method.Get, ReplaySafety.Safe)).also { check(http.pool.tryAcquire(it, false) == Pool.GOT) }
    private val first = begin(streamed())
    protected val current = AtomicReference(first)
    private val ended = AtomicInteger(0)
    private val resumed = AtomicInteger(0)

    /** A reception whose content goes to its caller, so that a late end would show in its stream. */
    private fun streamed(): Reception =
        Reception(http.core.state, BufferFactory.managed(), 1024).also { it.serve(Delivery.ToCaller(), CallTracking.Off, Redirects.Off) }

    private fun begin(reception: Reception): Begun = Begun(reception, reception.begin(0L, ex.lease.token))

    /** The attempt a late event is for. */
    protected abstract fun late(first: Begun): Begun

    /** The lane: the attempt ends, its caller is let go, and the lane says it again. */
    fun end() {
        if (!ended.compareAndSet(0, 1)) return
        first.reception.settle(first.turn, Reception.O_ENDED, END)
        first.reception.finish(first.turn).let { }
        first.reception.endStream(first.turn, END)
        resumed.set(1)
        val it = late(first)
        it.reception.piece(it.turn, foreignByteSegments(listOf(ReadBuffer.EMPTY_BUFFER)) {})
        it.reception.settle(it.turn, Reception.O_ENDED, END)
        it.reception.finish(it.turn).let { }
        it.reception.endStream(it.turn, END)
    }

    /** The caller, once let go: the next attempt. */
    fun callAgain() {
        if (resumed.get() != 0) next()
    }

    /** The caller leaves, and an interceptor runs the next attempt. */
    fun leave() {
        if (current.get() !== first) return
        first.reception.leave()
        next()
    }

    private fun next() {
        if (current.get() !== first) return
        val r = first.reception
        current.set(begin(if (r.isReusable) r else streamed()))
    }

    /** What the next attempt has been told, which is nothing. */
    fun told(): String {
        val now = current.get()
        if (now === first) return "fine"
        val r = now.reception
        return if (r.stream.isEnded || r.isReusable || r.outcome != Reception.O_NONE) "ended by the attempt before" else "fine"
    }

    private companion object {
        val END = End.PeerFinished
    }
}

/** The lane's events carry their own attempt's turn. */
class LateEventModel : LateLane() {
    override fun late(first: Begun): Begun = first

    @Operation(runOnce = true, nonParallelGroup = "lane")
    fun ends() = end()

    @Operation(nonParallelGroup = "caller")
    fun calls(): String {
        callAgain()
        return told()
    }

    @Operation(nonParallelGroup = "caller")
    fun leaves(): String {
        leave()
        return told()
    }
}

/** Control: they reach whichever attempt is current, as the events of a reused exchange once did. */
class CurrentAttemptModel : LateLane() {
    override fun late(first: Begun): Begun = current.get()

    @Operation(runOnce = true, nonParallelGroup = "lane")
    fun ends() = end()

    @Operation(nonParallelGroup = "caller")
    fun calls(): String {
        callAgain()
        return told()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(30)
        .invocationsPerIteration(1_000)
        .threads(2)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(1)

class LateEventLincheckTest {
    @Test
    fun aLateEventOfOneAttemptTellsTheNextNothing() = options().check(LateEventModel::class.java)
}

class CurrentAttemptLincheckTest {
    @Test
    fun theControlEndsTheNextAttemptAndIsCaught() {
        val caught = assertFailsWith<LincheckAssertionError> { options().check(CurrentAttemptModel::class.java) }
        assertContains(caught.message.orEmpty(), "ended by the attempt before")
    }
}
