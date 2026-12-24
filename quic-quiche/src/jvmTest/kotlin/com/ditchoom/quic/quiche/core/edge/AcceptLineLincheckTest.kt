package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.LeftUnread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Connections are offered to a line of one, end, and are accepted, in any order. When all is over each one that was offered has been given to
 * exactly one owner, the line counts nobody and nothing of those that ended, holds no place, and no accept sleeps beside one that waits.
 */
abstract class AcceptLineModel(
    private val ender: Ender,
) {
    /** Whom a connection that ended belongs to: whom the line says, or always the one that saw it end. */
    enum class Ender { AsksTheLine, TakesItAnyway }

    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    private val line = AcceptLine<Int>(assertIs<AcceptQueueLength.Made.Ok>(AcceptQueueLength.of(2)).length, 1.bytes)
    private val tickets = List(2) { line.ticket() }
    private val offered = List(2) { AtomicInteger() }
    private val owners = List(2) { AtomicInteger() }
    private val asleep = AtomicInteger()
    private val waited = AtomicInteger()

    private fun own(element: Int) {
        owners[element].incrementAndGet()
    }

    private fun offer(element: Int) {
        offered[element].set(1)
        tickets[element].arrivals.begins()
        when (line.offer(tickets[element], element)) {
            LineOffer.Kept -> Unit
            LineOffer.Full, LineOffer.Closed, LineOffer.Ended, LineOffer.Crowded -> own(element)
        }
    }

    private fun end(
        element: Int,
        left: LeftUnread,
    ) {
        val given =
            when (line.ends(tickets[element], left)) {
                Settled.Left, Settled.Crowded -> true
                Settled.Stays, Settled.NotHere -> ender == Ender.TakesItAnyway
            }
        if (given) own(element)
    }

    @Operation(runOnce = true)
    fun offerOne() = offer(0)

    @Operation(runOnce = true)
    fun offerAnother() = offer(1)

    @Operation(runOnce = true)
    fun oneEnds() = end(0, LeftUnread.Nothing)

    @Operation(runOnce = true)
    fun oneEndsUnread() = end(0, LeftUnread.Held(1L))

    /** Of the two that end so there is room for one. */
    @Operation(runOnce = true)
    fun anotherEndsUnread() = end(1, LeftUnread.Held(1L))

    @Operation(runOnce = true)
    fun oneReceives() = tickets[0].arrivals.arrived(1)

    @Operation(runOnce = true)
    fun accept() {
        asleep.set(1)
        CoroutineScope(Here).launch(start = CoroutineStart.UNDISPATCHED) { acceptOne() }
    }

    /** Its frame never ends: kotlinx ends one that waited with a short spin, which the model checker takes for a hang. */
    private suspend fun acceptOne() {
        line.next(got = { own(it) }, over = { })
        asleep.set(0)
        suspendCoroutine<Unit> { }
        error("it stays")
    }

    @Operation(runOnce = true)
    fun stop() = line.close()

    /** After everything else. */
    @Operation(runOnce = true)
    fun settle() {
        line.drain {
            waited.incrementAndGet()
            own(it)
        }
    }

    @Validate
    fun everyConnectionHasOneOwner() {
        for (element in 0..1) {
            check(owners[element].get() == offered[element].get()) { "connection $element has ${owners[element].get()} owners" }
        }
        check(line.waiting == 0) { "the line counts ${line.waiting}" }
        check(line.heldByEnded == 0L) { "the ended ones hold ${line.heldByEnded}" }
        check(line.arrivedForOpen == 0L) { "the open ones hold ${line.arrivedForOpen}" }
        check(line.depth == 0L) { "the line keeps ${line.depth} places" }
        check(waited.get() == 0 || asleep.get() == 0) { "a connection waits, and so does an accept" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread { actor(AcceptLineModel::offerOne) }
                    thread { actor(AcceptLineModel::oneEnds) }
                    thread { actor(AcceptLineModel::accept) }
                }
                post { actor(AcceptLineModel::settle) }
            }.addCustomScenario {
                initial { actor(AcceptLineModel::offerOne) }
                parallel {
                    thread { actor(AcceptLineModel::offerAnother) }
                    thread { actor(AcceptLineModel::oneEnds) }
                    thread { actor(AcceptLineModel::accept) }
                }
                post { actor(AcceptLineModel::settle) }
            }.addCustomScenario {
                initial { actor(AcceptLineModel::offerOne) }
                parallel {
                    thread { actor(AcceptLineModel::offerAnother) }
                    thread { actor(AcceptLineModel::oneEnds) }
                    thread { actor(AcceptLineModel::stop) }
                }
                post { actor(AcceptLineModel::settle) }
            }.addCustomScenario {
                parallel {
                    thread { actor(AcceptLineModel::offerOne) }
                    thread { actor(AcceptLineModel::oneEndsUnread) }
                    thread { actor(AcceptLineModel::accept) }
                }
                post { actor(AcceptLineModel::settle) }
            }.addCustomScenario {
                initial {
                    actor(AcceptLineModel::offerOne)
                    actor(AcceptLineModel::offerAnother)
                }
                parallel {
                    thread { actor(AcceptLineModel::oneEndsUnread) }
                    thread { actor(AcceptLineModel::anotherEndsUnread) }
                    thread { actor(AcceptLineModel::accept) }
                }
                post { actor(AcceptLineModel::settle) }
            }.addCustomScenario {
                initial { actor(AcceptLineModel::offerOne) }
                parallel {
                    thread { actor(AcceptLineModel::oneReceives) }
                    thread { actor(AcceptLineModel::oneEndsUnread) }
                    thread { actor(AcceptLineModel::accept) }
                }
                post { actor(AcceptLineModel::settle) }
            }.invocationsPerIteration(LincheckBudget.scaled(4_000))
}

class AcceptLineLincheckTest : AcceptLineModel(Ender.AsksTheLine) {
    @Test
    fun everyConnectionHasOneOwnerWhateverRaces() = options().check(this::class)
}

/** The control: a connection that ends takes itself back without asking whether an accept has it. */
class AcceptLineTakenTwiceLincheckTest : AcceptLineModel(Ender.TakesItAnyway) {
    @Test
    fun theModelCatchesTwoOwners() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(this::class) }
        assertContains(failure.message.orEmpty(), "owners")
    }
}
