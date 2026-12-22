package com.ditchoom.http.client

import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestHead
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/** A connection that counts its calls and says one goodbye when it is retired and carries none, as these models drive it. */
internal interface Counted {
    fun take(): Boolean

    fun giveBack()

    fun retire()

    /** The goodbyes said so far. */
    val goodbyes: Int
}

/** A real [SharedConnection] over a connection nothing is ever sent on. */
private class Real : Counted {
    private object Open : ClientConnection {
        override val version: HttpVersion get() = HttpVersion.Http2
        override val standing: ConnectionStanding get() = ConnectionStanding.Open

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall = error("no call is made")

        override suspend fun drain() = Unit

        override fun abort() = Unit

        override suspend fun awaitEnd(): Failure = End.WeFinished
    }

    private val said = AtomicInteger(0)

    /** With no idle time to watch, the one coroutine the connection starts is its goodbye: counted, and never run. */
    private val counting =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                said.incrementAndGet()
            }
        }
    private val scope = CoroutineScope(SupervisorJob() + counting)
    private val connection =
        SharedConnection(
            Open,
            PoolState(ConnectionScope(scope), silence = SilenceWatch(VirtualClock(), scope)),
            PoolLimits.Default.withIdleFor(Duration.INFINITE).withLifetime(Lifetime.Unbounded),
            VirtualClock(),
            scope,
        )

    override fun take(): Boolean = connection.take()

    override fun giveBack() = connection.giveBack()

    override fun retire() = connection.retire()

    override val goodbyes: Int get() = said.get()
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
