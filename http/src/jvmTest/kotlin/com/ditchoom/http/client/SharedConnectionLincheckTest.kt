@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestHead
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** A connection that counts its calls and says one goodbye when it is retired and carries none, as these models drive it. */
internal interface Counted {
    fun take(): Boolean

    fun giveBack()

    fun retire()

    /** Time passes: longer than a connection may be idle. */
    fun idles() = Unit

    /** The goodbyes said so far. */
    val goodbyes: Int
}

/** A real [SharedConnection] over a connection nothing is ever sent on. */
private class Real : Counted {
    private class Open(
        private val said: AtomicInteger,
    ) : ClientConnection {
        override val version: HttpVersion get() = HttpVersion.Http2
        override val standing: ConnectionStanding get() = ConnectionStanding.Open

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall = error("no call is made")

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun drain() {
            said.incrementAndGet()
        }

        override fun abort() = Unit

        override suspend fun awaitEnd(): Failure = End.WeFinished
    }

    private val said = AtomicInteger(0)
    private val time = AtomicLong(0)

    /** A clock whose waits never end: the reaper sleeps, and the look of [take] has to see that the connection was idle for too long. */
    private val clock =
        object : Clock {
            override fun now(): Nanos = Nanos(time.get())

            override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val connection =
        SharedConnection(
            Open(said),
            PoolState(ConnectionScope(scope), silence = SilenceWatch(clock, scope)),
            PoolLimits.Default.withIdleFor(IDLE).withLifetime(Lifetime.Unbounded),
            clock,
            AgeClock(clock, Calendar.None),
            scope,
        )

    override fun take(): Boolean = connection.take() === Taken.Got

    override fun idles() = time.set(2 * IDLE.inWholeNanoseconds)

    override fun giveBack() = connection.giveBack()

    override fun retire() = connection.retire()

    override val goodbyes: Int get() = said.get()

    private companion object {
        val IDLE = 5.seconds
    }
}

/** Control: looks whether it is leaving, and counts the call after. */
private class LooksThenCounts : Counted {
    private val count = AtomicInteger(0)
    private val leaving = AtomicInteger(0)
    private val said = AtomicInteger(0)

    override fun take(): Boolean {
        if (leaving.get() != 0) return false
        count.incrementAndGet()
        return true
    }

    override fun giveBack() {
        if (count.decrementAndGet() == 0 && leaving.get() != 0) said.incrementAndGet()
    }

    override fun retire() {
        if (leaving.compareAndSet(0, 1) && count.get() == 0) said.incrementAndGet()
    }

    override val goodbyes: Int get() = said.get()
}

/** Callers that take the connection, calls that end, and a pool that retires it, all at once. Every answer is "fine" in every order. */
abstract class CountedModel {
    internal abstract val connection: Counted
    private val held = AtomicInteger(0)

    fun taken(): String {
        val before = connection.goodbyes
        if (!connection.take()) return "fine"
        held.incrementAndGet()
        return if (before == 0) "fine" else "lent after its goodbye"
    }

    fun ended(): String {
        while (true) {
            val now = held.get()
            if (now == 0) return "fine"
            if (held.compareAndSet(now, now - 1)) break
        }
        // This call is still on it.
        val early = connection.goodbyes
        connection.giveBack()
        return if (early == 0) "fine" else "goodbye over a call"
    }

    fun retired(): String {
        connection.retire()
        return "fine"
    }

    /** When all is done: retired with nothing on it, it has said goodbye once. */
    fun settled() {
        while (held.get() > 0) ended().let { }
        connection.retire()
        check(connection.goodbyes == 1) { "goodbyes: ${connection.goodbyes}" }
    }
}

class SharedConnectionModel : CountedModel() {
    override val connection: Counted = Real()

    @Operation
    fun takes() = taken()

    @Operation
    fun ends() = ended()

    @Operation
    fun retires() = retired()

    @Operation
    fun idles() = connection.idles()

    @Validate
    fun settles() = settled()
}

class LooksThenCountsModel : CountedModel() {
    override val connection: Counted = LooksThenCounts()

    @Operation
    fun takes() = taken()

    @Operation
    fun ends() = ended()

    @Operation
    fun retires() = retired()

    @Validate
    fun settles() = settled()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(30)
        .invocationsPerIteration(1_000)
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)

class SharedConnectionLincheckTest {
    @Test
    fun itSaysOneGoodbyeAndNeverOverACall() = options().check(SharedConnectionModel::class.java)
}

class LooksThenCountsLincheckTest {
    @Test
    fun theControlLendsAConnectionThatSaidGoodbyeAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LooksThenCountsModel::class.java) }.let { }
    }
}

/**
 * A connection whose standing goes Open, Suspect, Open, Draining, one step for each [flip], and the real [SharedConnection] over it.
 * Callers take, ask for its answer ([SharedConnection.settled]) and give back while it flips. Whatever the order: nothing is lent
 * while the whole of the call saw it suspect or draining, a retired connection with nothing on it says one goodbye, and none over a call.
 */
class SharedConnectionStandingModel {
    /** 0 Open, 1 Suspect, 2 Open, 3 Draining. */
    private val phase = AtomicInteger(0)
    private val said = AtomicInteger(0)
    private val held = AtomicInteger(0)

    /** What went wrong, said at the end: a result that a sequential run gives too is no failure to Lincheck. */
    private val wrong = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** Of the suspect time: complete once it is not. */
    private val sign = CompletableDeferred<Unit>()
    private val time = AtomicLong(0)

    // Suspect with its time up: asking never waits, so that no operation is left suspended for a model to resume (the wait is in the clock tests).
    private val standing: ConnectionStanding
        get() =
            when (phase.get()) {
                1 -> ConnectionStanding.Suspect(Nanos(0))
                3 -> ConnectionStanding.Draining
                else -> ConnectionStanding.Open
            }

    private val flipping =
        object : ClientConnection {
            override val version: HttpVersion get() = HttpVersion.Http2
            override val standing: ConnectionStanding get() = this@SharedConnectionStandingModel.standing

            override fun begin(
                request: RequestHead,
                content: MessageContent,
                events: CallEvents,
            ): BegunCall = error("no call is made")

            override suspend fun awaitSign() = sign.await()

            override fun letGo(lent: ReadBuffer) = Unit

            override suspend fun drain() {
                said.incrementAndGet()
            }

            override fun abort() = Unit

            override suspend fun awaitEnd(): Failure = End.WeFinished
        }

    private val clock =
        object : Clock {
            override fun now(): Nanos = Nanos(time.get())

            override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val connection =
        SharedConnection(
            flipping,
            PoolState(ConnectionScope(scope), silence = SilenceWatch(clock, scope)),
            PoolLimits.Default.withLifetime(Lifetime.Unbounded),
            clock,
            AgeClock(clock, Calendar.None),
            scope,
        )

    @Operation
    fun flips() {
        while (true) {
            val before = phase.get()
            if (before == 3) return
            if (!phase.compareAndSet(before, before + 1)) continue
            // Its sign of life, or its end, is the step out of suspect.
            if (before == 1) sign.complete(Unit)
            return
        }
    }

    @Operation
    fun takes(): String {
        val before = phase.get()
        val got = connection.take() === Taken.Got
        val after = phase.get()
        if (!got) return "fine"
        held.incrementAndGet()
        if (before == after && (before == 1 || before == 3)) wrong.add("lent while it was ${if (before == 1) "suspect" else "draining"}")
        return "fine"
    }

    @Operation
    suspend fun settles(): String {
        val before = phase.get()
        val got = connection.settled() === Taken.Got
        val after = phase.get()
        // It takes no place: a caller that was told it takes calls asks [take] next.
        if (!got) return "fine"
        if (before == after && (before == 1 || before == 3)) wrong.add("lent while it was ${if (before == 1) "suspect" else "draining"}")
        return "fine"
    }

    @Operation
    fun ends(): String {
        while (true) {
            val now = held.get()
            if (now == 0) return "fine"
            if (held.compareAndSet(now, now - 1)) break
        }
        val early = said.get()
        connection.giveBack()
        if (early != 0) wrong.add("goodbye over a call")
        return "fine"
    }

    @Validate
    fun settlesAtTheEnd() {
        while (held.get() > 0) ends().let { }
        connection.retire()
        check(said.get() == 1) { "goodbyes: ${said.get()}" }
        check(wrong.isEmpty()) { wrong.toString() }
    }
}

class SharedConnectionStandingLincheckTest {
    @Test
    fun aConnectionThatFlipsBetweenOpenSuspectAndDrainingIsNeverLentWhileItIsNotOpenAndSaysOneGoodbye() =
        options().check(SharedConnectionStandingModel::class.java)
}
