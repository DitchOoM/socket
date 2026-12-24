package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.Arrival
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * An acceptor of either kind and one of bidirectional streams share the queues of a connection: each waits for one stream and keeps it, while
 * streams of both kinds come, one of the two is cancelled, and the connection ends. An acceptor runs where it is resumed, so the model checker
 * orders each of its steps. In the end every stream was taken once or is still there, and no acceptor sleeps beside one it could have, or
 * after the end.
 */
abstract class TwoAcceptorsModel {
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    /** The connection's end, as the queues raise it. */
    protected class Ended : IllegalStateException()

    protected enum class Acceptor { NotThere, Waits, HasOne, WasCancelled, HeardTheEnd }

    internal val queues = IncomingQueues()
    private val offered = AtomicInteger()
    private val ended = AtomicInteger()
    private val either = AtomicReference(Acceptor.NotThere)
    private val bidirectional = AtomicReference(Acceptor.NotThere)
    private var ofEither: Job = Job()
    private var ofBidirectional: Job = Job()
    private var bidirectionalLeft = 0
    private var unidirectionalLeft = 0

    /** Takes one of either kind and says so in [either], in the frame that waits, which has to call [stay] last. */
    protected abstract suspend fun acceptEither(either: AtomicReference<Acceptor>)

    private suspend fun acceptBidirectional() {
        try {
            queues.bidirectional.take()
            bidirectional.set(Acceptor.HasOne)
        } catch (_: Ended) {
            bidirectional.set(Acceptor.HeardTheEnd)
        } catch (_: CancellationException) {
            bidirectional.set(Acceptor.WasCancelled)
        }
        stay()
        error("it stays")
    }

    /**
     * The frame that waited never ends: kotlinx ends one with a short spin while another thread is still on its way out of it, and the model
     * checker takes that for a hang.
     */
    protected suspend fun stay() = suspendCoroutine<Unit> { }

    @Operation(runOnce = true)
    fun oneOfEitherWaits() {
        either.set(Acceptor.Waits)
        ofEither = CoroutineScope(Here).launch(start = CoroutineStart.UNDISPATCHED) { acceptEither(either) }
    }

    @Operation(runOnce = true)
    fun oneOfBidirectionalWaits() {
        bidirectional.set(Acceptor.Waits)
        ofBidirectional = CoroutineScope(Here).launch(start = CoroutineStart.UNDISPATCHED) { acceptBidirectional() }
    }

    /** The loop alone offers and ends, so no stream comes after the end: the scenarios keep both on one thread. */
    private fun offer(id: Long) {
        offered.incrementAndGet()
        queues.offer(PeerStream(id, Arrival.Confirmed))
    }

    @Operation
    fun offerBidirectional() = offer(BIDI)

    @Operation
    fun offerUnidirectional() = offer(UNI)

    @Operation(runOnce = true)
    fun cancelEither() = ofEither.cancel()

    @Operation(runOnce = true)
    fun cancelBidirectional() = ofBidirectional.cancel()

    @Operation(runOnce = true)
    fun end() {
        queues.close(Ended())
        ended.set(1)
    }

    /** After everything else. */
    @Operation(runOnce = true)
    fun settle() {
        while (queues.bidirectional.poll({ true }, { false })) bidirectionalLeft++
        while (queues.unidirectional.poll({ true }, { false })) unidirectionalLeft++
    }

    @Validate
    fun everyStreamHasOneOwner() {
        val left = bidirectionalLeft + unidirectionalLeft
        val owned = left + listOf(either, bidirectional).count { it.get() == Acceptor.HasOne }
        val eitherSleeps = either.get() == Acceptor.Waits
        val bidirectionalSleeps = bidirectional.get() == Acceptor.Waits
        check(owned == offered.get()) { "a stream was lost: ${offered.get()} came, and $owned have an owner" }
        check(!(eitherSleeps && left > 0)) { "a stream waits, and so does the acceptor of either kind" }
        check(!(bidirectionalSleeps && bidirectionalLeft > 0)) { "a stream waits, and so does the acceptor of its kind" }
        check(ended.get() == 0 || !(eitherSleeps || bidirectionalSleeps)) { "an acceptor sleeps after the end" }
    }

    private companion object {
        const val BIDI = 1L
        const val UNI = 3L
    }
}

class IncomingQueuesModel : TwoAcceptorsModel() {
    override suspend fun acceptEither(either: AtomicReference<Acceptor>) {
        try {
            queues.receive(Handled.Both)
            either.set(Acceptor.HasOne)
        } catch (_: Ended) {
            either.set(Acceptor.HeardTheEnd)
        } catch (_: CancellationException) {
            either.set(Acceptor.WasCancelled)
        }
        stay()
        error("it stays")
    }
}

/** Control: the acceptor of either kind waits for the word of one queue alone. */
class WordOfOneQueueModel : TwoAcceptorsModel() {
    override suspend fun acceptEither(either: AtomicReference<Acceptor>) {
        try {
            while (!queues.bidirectional.poll({ true }, { queues.unidirectional.poll({ true }, { false }) })) {
                queues.bidirectional.awaitReady()
            }
            either.set(Acceptor.HasOne)
        } catch (_: Ended) {
            either.set(Acceptor.HeardTheEnd)
        } catch (_: CancellationException) {
            either.set(Acceptor.WasCancelled)
        }
        stay()
        error("it stays")
    }
}

class IncomingQueuesLincheckTest {
    /**
     * Both wait, or one of them begins to as the streams come. An acceptor that begins to wait is offered only what the other one cannot take
     * from it: one that is woken for nothing in the middle of its first wait spins in kotlinx until that is over, which the model checker takes
     * for a hang.
     */
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                initial {
                    actor(TwoAcceptorsModel::oneOfEitherWaits)
                    actor(TwoAcceptorsModel::oneOfBidirectionalWaits)
                }
                parallel {
                    thread {
                        actor(TwoAcceptorsModel::offerBidirectional)
                        actor(TwoAcceptorsModel::offerUnidirectional)
                    }
                    thread { actor(TwoAcceptorsModel::cancelBidirectional) }
                }
                post { actor(TwoAcceptorsModel::settle) }
            }.addCustomScenario {
                initial {
                    actor(TwoAcceptorsModel::oneOfEitherWaits)
                    actor(TwoAcceptorsModel::oneOfBidirectionalWaits)
                }
                parallel {
                    thread {
                        actor(TwoAcceptorsModel::offerBidirectional)
                        actor(TwoAcceptorsModel::end)
                    }
                    thread { actor(TwoAcceptorsModel::cancelEither) }
                }
                post { actor(TwoAcceptorsModel::settle) }
            }.addCustomScenario {
                initial { actor(TwoAcceptorsModel::oneOfBidirectionalWaits) }
                parallel {
                    thread { actor(TwoAcceptorsModel::offerUnidirectional) }
                    thread { actor(TwoAcceptorsModel::oneOfEitherWaits) }
                }
                post { actor(TwoAcceptorsModel::settle) }
            }.addCustomScenario {
                initial { actor(TwoAcceptorsModel::oneOfEitherWaits) }
                parallel {
                    thread {
                        actor(TwoAcceptorsModel::offerBidirectional)
                        actor(TwoAcceptorsModel::offerUnidirectional)
                    }
                    thread { actor(TwoAcceptorsModel::oneOfBidirectionalWaits) }
                }
                post { actor(TwoAcceptorsModel::settle) }
            }.invocationsPerIteration(LincheckBudget.scaled(2_000))

    @Test
    fun everyStreamHasOneOwnerAndNoAcceptorIsForgotten() = options().check(IncomingQueuesModel::class.java)

    @Test
    fun anAcceptorThatHearsOfOneKindSleepsBesideTheOther() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(WordOfOneQueueModel::class.java) }
        assertContains(failure.message.orEmpty(), "a stream waits, and so does the acceptor of either kind")
    }
}
