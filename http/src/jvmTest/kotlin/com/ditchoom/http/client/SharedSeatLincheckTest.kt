@file:OptIn(ExperimentalSansIoApi::class, ProtocolAuthor::class)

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
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The real [SharedSeat] with a connection that went silent in its place: callers dial beside it, the dials fail or bring a connection, and
 * the silent one gives its sign of life, each on a thread of its own. Whatever the order: every caller is told, and of the connections that
 * are well just one is not on its way out. None well is given up for nothing, and none is left that nobody can use.
 *
 * [RetiredForItModel] is the control: the connection that answered is given up beside the seat's back. It must fail.
 */
internal abstract class SharedSeatModel {
    private class Wire : ClientConnection {
        @Volatile
        override var standing: ConnectionStanding = ConnectionStanding.Open
        val goodbyes = AtomicInteger()
        val sign = CompletableDeferred<Unit>()
        private val over = CompletableDeferred<Failure>()
        override val version: HttpVersion get() = HttpVersion.Http2

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall = error("no call is made")

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun awaitSign() = sign.await()

        override suspend fun drain() {
            goodbyes.incrementAndGet()
            over.complete(End.WeFinished)
        }

        override fun abort() {
            goodbyes.incrementAndGet()
            over.complete(End.WeFinished)
        }

        override suspend fun awaitEnd(): Failure = over.await()
    }

    private class Site : Held() {
        override fun over() = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val clock = VirtualClock()
    private val settings = HttpSettings.Default.withPool(PoolLimits.Default.withLifetime(Lifetime.Unbounded))
    private val makings =
        Makings(
            TransportDials(VirtualTransport(clock)),
            settings,
            PoolState(ConnectionScope(scope), silence = SilenceWatch(clock, scope)),
            scope,
        )
    private val dials = ConcurrentLinkedQueue<CompletableDeferred<Seated>>()
    private val site = Site().also { it.hold() }
    private val seat =
        SharedSeat(site, makings) {
            val dial = CompletableDeferred<Seated>()
            dials.add(dial)
            // As a connector's: one cancelled as it had its connection closes it, for nobody else knows of it.
            try {
                dial.await()
            } catch (cancelled: CancellationException) {
                if (!dial.complete(Seated.Failed(End.WeFinished))) (dial.getCompleted() as? Seated.On)?.connection?.connection?.abort()
                throw cancelled
            }
        }
    private val fresh = ConcurrentLinkedQueue<Wire>()
    private val silent = Wire()
    private val asked = AtomicInteger()
    private val told = AtomicInteger()

    init {
        call()
        dials.poll()!!.complete(Seated.On(shared(silent))).let { }
        silent.standing = ConnectionStanding.Suspect(Nanos(0))
    }

    private fun shared(wire: Wire) = SharedConnection(wire, makings.state, settings.pool, clock, makings.ages, scope).also { made(it) }

    /** The connection that went silent, as the seat has it. */
    protected var first: Any? = null
        private set

    private fun made(connection: SharedConnection) {
        if (first == null) first = connection
    }

    /** A call finds the connection silent for too long and waits for a dial. */
    @Operation
    fun call() {
        asked.incrementAndGet()
        val waits: suspend () -> Came = { seat.dialled(CallMeter.Off) }
        waits.startCoroutine(
            object : Continuation<Came> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Came>) {
                    result.getOrThrow()
                    told.incrementAndGet()
                }
            },
        )
    }

    /** The oldest dial finds no network. */
    @Operation
    fun fails() {
        (dials.poll() ?: return).complete(Seated.Failed(End.WeFinished)).let { }
    }

    /** The oldest dial brings a connection. */
    @Operation
    fun comes() {
        val dial = dials.poll() ?: return
        val wire = Wire()
        if (dial.complete(Seated.On(shared(wire)))) fresh.add(wire)
    }

    /** The silent connection gives its sign of life. */
    @Operation(runOnce = true)
    open fun answers() {
        silent.standing = ConnectionStanding.Open
        silent.sign.complete(Unit).let { }
    }

    @Validate
    fun oneIsKeptAndEverybodyIsTold() {
        while (dials.isNotEmpty()) fails()
        check(told.get() == asked.get()) { "${told.get()} of ${asked.get()} callers were told" }
        if (silent.standing !== ConnectionStanding.Open) return
        val kept = (fresh + silent).count { it.goodbyes.get() == 0 }
        check(kept == 1) { "$kept connections are kept of ${fresh.size + 1} that are well" }
    }
}

internal class RealSharedSeatModel : SharedSeatModel()

internal class RetiredForItModel : SharedSeatModel() {
    override fun answers() {
        super.answers()
        (first as SharedConnection).retire()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(250)
        .addCustomScenario {
            initial { actor(SharedSeatModel::call) }
            parallel {
                thread { actor(SharedSeatModel::answers) }
                thread { actor(SharedSeatModel::fails) }
            }
        }.addCustomScenario {
            initial {
                actor(SharedSeatModel::call)
                actor(SharedSeatModel::fails)
            }
            parallel {
                thread { actor(SharedSeatModel::answers) }
                thread { actor(SharedSeatModel::call) }
            }
        }.addCustomScenario {
            initial { actor(SharedSeatModel::call) }
            parallel {
                thread { actor(SharedSeatModel::answers) }
                thread { actor(SharedSeatModel::comes) }
                thread { actor(SharedSeatModel::call) }
            }
        }

class SharedSeatLincheckTest {
    @Test
    fun aConnectionThatAnswersLateKeepsItsPlaceUnlessAnotherHasIt() = options().check(RealSharedSeatModel::class.java)
}

class RetiredForItLincheckTest {
    @Test
    fun aConnectionGivenUpForNothingIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(RetiredForItModel::class.java) }.let { }
    }
}
