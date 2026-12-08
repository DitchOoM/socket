package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [LanesOwed] as a socket uses it, around one connection: whoever is inside writes the connection's next datagram and
 * sends it, unless a lane handed over earlier still holds datagrams; a caller whose send is refused, or that goes behind
 * such a lane, hands its lane to the loop. The loop takes handed lanes, sends them oldest first, and sends its own batch
 * only once no lane is owed, holding the connection until then. The socket may die: from then on the loop drops what
 * lanes and its own batch hold, and a caller's send reaches no wire. The audit: datagrams reach the wire in the order
 * they were written, and once every thread is done no lane is owed and every datagram was sent or dropped.
 */
abstract class LanesOwedModel(
    private val behindLanes: Boolean,
    private val dropsOnDeath: Boolean = true,
) {
    private val owed = LanesOwed()
    private val owner = AtomicInteger(NOBODY)
    private val written = AtomicInteger()
    private val handed = ConcurrentLinkedQueue<Int>()
    private val wire = ConcurrentLinkedQueue<Int>()
    private val waiting = ArrayDeque<Int>()
    private val dropped = AtomicInteger()
    private val socket = AtomicInteger(LIVE)
    private var held = NONE

    @Operation
    fun callerRefused() = caller(Room.Full)

    @Operation
    fun callerWithRoom() = caller(Room.Open)

    /** Any thread: the socket dies, as a caller's send or the loop's receive finds it. */
    @Operation
    fun socketDies() = socket.set(DEAD)

    @Operation(nonParallelGroup = LOOP)
    fun loopPass() {
        while (true) waiting.addLast(handed.poll() ?: break)
        while (waiting.isNotEmpty()) {
            if (!dropsOnDeath && socket.get() == DEAD) return
            put(waiting.removeFirst())
            owed.finished()
        }
        if (held != NONE) {
            if (!clear()) return
            put(held)
            held = NONE
            owner.set(NOBODY)
        }
        if (!owner.compareAndSet(NOBODY, LOOP_INSIDE)) return
        val datagram = written.getAndIncrement()
        if (clear()) {
            put(datagram)
            owner.set(NOBODY)
        } else {
            // The connection stays the loop's until its datagram is out.
            held = datagram
        }
    }

    /** After every thread has finished: the loop passes until nothing is owed, and the wire is in write order. */
    @Validate
    fun validate() {
        loopPass()
        loopPass()
        val sent = wire.toList()
        check(held == NONE && owed.ahead() == LanesAhead.None && sent.size + dropped.get() == written.get()) {
            "unsent: $sent, ${dropped.get()} dropped of ${written.get()}"
        }
        check(sent == sent.sorted()) { "out of write order: $sent" }
    }

    private fun caller(room: Room) {
        if (!owner.compareAndSet(NOBODY, CALLER_INSIDE)) return
        val datagram = written.getAndIncrement()
        if (room == Room.Open && clear()) {
            put(datagram)
        } else {
            owed.handedOver()
            handed.add(datagram)
        }
        owner.set(NOBODY)
    }

    /** The socket takes [datagram], or drops it once it died. */
    private fun put(datagram: Int) {
        when (socket.get()) {
            LIVE -> wire.add(datagram)
            else -> dropped.incrementAndGet()
        }
    }

    private fun clear(): Boolean = !behindLanes || owed.ahead() == LanesAhead.None

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(LanesOwedSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private enum class Room { Open, Full }

    private companion object {
        const val LOOP = "loop"
        const val NONE = -1
        const val NOBODY = 0
        const val CALLER_INSIDE = 1
        const val LOOP_INSIDE = 2
        const val LIVE = 0
        const val DEAD = 1
    }
}

class LanesOwedLincheckTest : LanesOwedModel(behindLanes = true) {
    @Test
    fun datagramsReachTheWireInTheOrderTheirConnectionWroteThem() {
        options().check(this::class)
    }
}

/** The control: senders that ignore the lanes owed. The model must catch the reordering. */
class LanesOwedIgnoredLincheckTest : LanesOwedModel(behindLanes = false) {
    @Test
    fun theModelCatchesASendAheadOfAnOwedLane() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a loop that stops at a dead socket and leaves its waiting lanes owed. The model must catch the leak. */
class LanesOwedKeptPastDeathLincheckTest : LanesOwedModel(behindLanes = true, dropsOnDeath = false) {
    @Test
    fun theModelCatchesALaneOwedPastItsSocketsDeath() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class LanesOwedSpec {
    fun callerRefused() = Unit

    fun callerWithRoom() = Unit

    fun loopPass() = Unit

    fun socketDies() = Unit
}
