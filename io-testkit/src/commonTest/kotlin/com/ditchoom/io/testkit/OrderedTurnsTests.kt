@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.OrderBroken
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.sansio.testkit.orders.theOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The turns of coroutines as events: what one does between two turns of another is found, with no thread and no real time. */
class OrderedTurnsTests {
    @Test
    fun twoCoroutinesOfTwoTurnsGoInEverySixOrders() {
        val seen = HashSet<String>()
        val run =
            everyOrder {
                val on = turns()
                val order = StringBuilder()
                for (name in listOf("a", "b")) {
                    CoroutineScope(on + CoroutineName(name)).launch {
                        order.append(name)
                        kotlinx.coroutines.yield()
                        order.append(name)
                    }
                }
                inTheEnd("seen") { seen.add(order.toString()).let { true } }
            }
        assertTrue(run.isComplete)
        assertEquals(setOf("aabb", "abab", "abba", "baab", "baba", "bbaa"), seen)
    }

    /** The planted fault is that of a pump which hears of the peer's close a turn after its engine did: a call in between uses the dead connection. */
    @Test
    fun aCallBetweenTheEndAndTheTurnThatTellsOfItIsFound() {
        val world: com.ditchoom.sansio.testkit.orders.World.() -> Unit = {
            val on = turns()
            val told = CompletableDeferred<Unit>()
            var engineEnded = false
            var pumpKnows = false
            CoroutineScope(on + CoroutineName("the pump")).launch {
                told.await()
                pumpKnows = true
            }
            may("the peer closes", ends = Ends.OnThePeersSide) {
                engineEnded = true
                told.complete(Unit).let { }
            }
            calls("the call", on) {
                when {
                    pumpKnows || !engineEnded -> Outcome.ok("answered")
                    else -> Outcome.failed(End.WeFinished)
                }
            }
            oneFact("the peer has closed") {
                holder("the engine") { engineEnded }
                holder("the pump") { pumpKnows }
            }
        }
        val broken = assertFailsWith<OrderBroken> { everyOrder(world = world) }
        assertEquals("no end names the wrong side", broken.rule)
        assertContains(broken.order, "the peer closes")
        assertFailsWith<OrderBroken> { theOrder(*broken.order.toTypedArray(), world = world) }
    }

    @Test
    fun aTimeoutRunsOnTheWorldsClock() {
        val seen = HashSet<String>()
        everyOrder {
            val on = turns()
            val answer = CompletableDeferred<String>()
            comes("the answer") { answer.complete("answer").let { } }
            calls("the wait", on) { Outcome.ok(withTimeoutOrNull(5.seconds) { answer.await() } ?: "timeout") }.let { wait ->
                inTheEnd("seen") { seen.add("${wait.isAnswered} after ${clock.now().raw / 1_000_000_000} s").let { true } }
            }
        }.assertComplete()
        assertEquals(setOf("false after 0 s", "true after 0 s", "true after 5 s"), seen)
    }

    @Test
    fun aCallMayBeCancelledAtAnyTimeBeforeItsAnswer() {
        val seen = HashSet<Boolean>()
        everyOrder {
            var finished = false
            calls("the wait", turns(), cancelledBy = CancelledBy.TheEvent("the caller leaves")) {
                delay(1.seconds)
                finished = true
                Outcome.Ok
            }.let { }
            inTheEnd("seen") { seen.add(finished).let { true } }
        }.assertComplete()
        assertEquals(setOf(true, false), seen)
    }
}
