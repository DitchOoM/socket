package com.ditchoom.sansio.testkit.orders

import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What [everyOrder] runs, what it leaves out, and what it says of a fault, on worlds small enough to count by hand. */
class EveryOrderTest {
    @Test
    fun threeEventsThatReachEverybodyRunInAllSixOrders() {
        val seen = HashSet<String>()
        val run =
            everyOrder {
                val order = StringBuilder()
                for (name in listOf("a", "b", "c")) comes(name) { order.append(name) }
                inTheEnd("seen") { seen.add(order.toString()).let { true } }
            }
        assertEquals(setOf("abc", "acb", "bac", "bca", "cab", "cba"), seen)
        assertEquals(6, run.orders)
        assertTrue(run.isComplete)
    }

    /** One that may never come is also left out: every order of every part of the three. */
    @Test
    fun whatMayComeMayAlsoNeverCome() {
        val seen = HashSet<String>()
        everyOrder {
            val order = StringBuilder()
            for (name in listOf("a", "b", "c")) may(name) { order.append(name) }
            inTheEnd("seen") { seen.add(order.toString()).let { true } }
        }
        assertEquals(1 + 3 + 6 + 6, seen.size)
    }

    @Test
    fun eventsOfDifferentPartiesRunInOneOrder() {
        val run =
            everyOrder {
                repeat(8) { i -> comes("event $i", party("party $i")) {} }
            }
        assertEquals(1, run.orders)
        assertTrue(run.isComplete)
        assertTrue(run.independentPairs > 0)
    }

    /** A rule that looks at two parties sees every state the two can be in together, not only where they end. */
    @Test
    fun aRuleOverTwoPartiesSeesEveryStateBetween() {
        val broken =
            assertFailsWith<OrderBroken> {
                everyOrder {
                    val left = party("left")
                    val right = party("right")
                    var l = 0
                    var r = 0
                    comes("left up", left) { l = 1 }
                    comes("left down", left, whenever = { l == 1 }) { l = 2 }
                    comes("right up", right) { r = 1 }
                    comes("right down", right, whenever = { r == 1 }) { r = 2 }
                    always("right is not up while left is not", left, right) { !(l == 0 && r == 2) }
                }
            }
        assertEquals(listOf("right up", "right down"), broken.order)
    }

    /**
     * Random worlds, each run twice: with what every event reaches said, and with nothing said, which runs every order there is. Both must end
     * in the same states: an order that was left out and mattered would be missing.
     */
    @Test
    fun whatIsLeftOutNeverMatters() {
        val dice = Dice(7)
        repeat(300) { world ->
            val parties = 2 + dice.below(2)
            val events = 3 + dice.below(3)
            val reaches = List(events) { dice.below(parties) to dice.below(parties) }
            val needs = List(events) { if (it > 0 && dice.below(3) == 0) dice.below(it) else -1 }
            val undoes = List(events) { if (dice.below(4) == 0) dice.below(events) else -1 }
            val optional = List(events) { dice.below(3) == 0 }

            fun ends(said: Boolean): Pair<Set<String>, OrdersRun> {
                val ends = HashSet<String>()
                val run =
                    everyOrder(Effort.Default.withRuns(100_000)) {
                        val who = List(parties) { party("p$it") }
                        val state = IntArray(parties)
                        val came = BooleanArray(events)
                        val off = BooleanArray(events)
                        for (e in 0 until events) {
                            val (x, y) = reaches[e]
                            // The guard reads what [needs] and [undoes] name, so their parties are reached too.
                            val reached = HashSet<Int>().apply { addAll(listOf(x, y)) }
                            if (needs[e] >= 0) reached += reaches[needs[e]].first
                            for (other in 0 until events) if (undoes[other] == e) reached += reaches[other].first
                            val on = if (said) reached.map { who[it] }.toTypedArray() else emptyArray()
                            val whenever = { !off[e] && (needs[e] < 0 || came[needs[e]]) }
                            val act = {
                                came[e] = true
                                if (undoes[e] >= 0 && undoes[e] != e) off[undoes[e]] = true
                                state[x] = state[x] * 3 + e + 1
                                state[y] = state[y] * 5 + state[x]
                            }
                            if (optional[e]) {
                                may(
                                    "e$e",
                                    *on,
                                    whenever = whenever,
                                    act = act,
                                )
                            } else {
                                comes("e$e", *on, whenever = whenever, act = act)
                            }
                        }
                        inTheEnd("seen") { ends.add(state.joinToString()).let { true } }
                    }
                assertTrue(run.isComplete)
                return ends to run
            }
            val (every, all) = ends(said = false)
            val (reduced, some) = ends(said = true)
            assertEquals(every, reduced, "world $world: $reaches needs $needs undoes $undoes optional $optional")
            assertTrue(some.orders <= all.orders, "world $world: ${some.orders} of ${all.orders}")
        }
    }

    @Test
    fun anEventThatReachesMoreThanWasSaidIsFound() {
        val wrong =
            assertFailsWith<IllegalStateException> {
                everyOrder {
                    var shared = 0
                    val a = party("a")
                    val b = party("b")
                    comes("a writes", a) { shared = 1 }
                    comes("b reads", b) { if (shared == 1) comes("b goes on", b) {} }
                }
            }
        assertContains(wrong.message!!, "it matters which comes first")
    }

    @Test
    fun aFaultIsToldAsItsShortestOrderAndThatOrderBreaksItAgain() {
        val world: World.() -> Unit = {
            var open = false
            var closed = false
            may("the app opens") { open = true }
            may("noise") {}
            may("more noise") {}
            may("the peer closes", ends = Ends.OnThePeersSide) { closed = true }
            may("the app sends", whenever = { open }) { check(!closed) { "sent on a closed connection" } }
        }
        val broken = assertFailsWith<OrderBroken> { everyOrder(world = world) }
        assertEquals(setOf("the app opens", "the peer closes", "the app sends"), broken.order.toSet())
        assertEquals("the app sends", broken.order.last())
        assertContains(broken.message!!, "sent on a closed connection")
        assertContains(broken.message!!, "theOrder(")
        assertFailsWith<OrderBroken> { theOrder(*broken.order.toTypedArray(), world = world) }
        theOrder("the app opens", "the app sends", "the peer closes", world = world)
        val wrong = assertFailsWith<IllegalArgumentException> { theOrder("the app sends", world = world) }
        assertContains(wrong.message!!, "\"the app sends\" cannot come here")
    }

    @Test
    fun aWaitThatOnlySomethingOptionalWouldAnswerIsAHang() {
        val broken =
            assertFailsWith<OrderBroken> {
                everyOrder {
                    val wait = awaits("the answer")
                    may("the peer closes") { wait.answered("closed") }
                }
            }
        assertEquals("every wait is answered", broken.rule)
        assertEquals(emptyList(), broken.order)
    }

    @Test
    fun anEndIsNeverToldOfTheWrongSide() {
        val broken =
            assertFailsWith<OrderBroken> {
                everyOrder {
                    val wait = awaits("the call")
                    var peerClosed = false
                    comes("the peer closes", ends = Ends.OnThePeersSide) { peerClosed = true }
                    comes("the call is cut", whenever = { peerClosed }) { wait.failed(End.WeFinished) }
                }
            }
        assertEquals("no end names the wrong side", broken.rule)
        everyOrder {
            val wait = awaits("the call")
            comes("the peer closes", ends = Ends.OnThePeersSide) { wait.failed(End.PeerFinished) }
        }.assertComplete()
    }

    @Test
    fun memoryThatIsNotGivenBackAndAnAnswerGivenTwiceAreFaults() {
        assertEquals(
            "no memory is kept",
            assertFailsWith<OrderBroken> {
                everyOrder { comes("a buffer is taken") { memory.allocate(8.bytes).let { } } }
            }.rule,
        )
        assertEquals(
            "every wait is answered once",
            assertFailsWith<OrderBroken> {
                everyOrder {
                    val wait = awaits("the call")
                    comes("the answer") { wait.answered(1) }
                    comes("the end") { wait.answered(2) }
                }
            }.rule,
        )
    }

    @Test
    fun aTimerMayGoOffBeforeWhatIsOnItsWayUnlessTimeIsHeldBack() {
        fun orders(held: Boolean): Pair<Set<String>, OrdersRun> {
            val seen = HashSet<String>()
            val run =
                everyOrder {
                    if (held) time = Time.WhenAllIsQuiet
                    val order = StringBuilder()
                    clock.wakeAt(Nanos(5_000_000), kotlin.coroutines.EmptyCoroutineContext) { order.append("timer") }.let { }
                    comes("the answer") { order.append("answer") }
                    inTheEnd("seen") { seen.add(order.toString()).let { true } }
                }
            return seen to run
        }
        val (every, whole) = orders(held = false)
        assertEquals(setOf("answertimer", "timeranswer"), every)
        assertTrue(whole.isComplete)
        val (some, part) = orders(held = true)
        assertEquals(setOf("answertimer"), some)
        assertFalse(part.isComplete)
        assertContains("$part", "no timer went off")
    }

    @Test
    fun withTooManyOrdersTheRunSaysWhatIsLeftAndDrawsMore() {
        val world: World.() -> Unit = { repeat(9) { i -> comes("event $i") {} } }
        val run = everyOrder(Effort.Default.withRuns(50).withSamples(20, seed = 3), world)
        assertEquals(50, run.orders)
        assertEquals(20, run.sampled)
        assertNotEquals(0, run.left)
        assertContains("$run", "NOT every one")
        assertContains("$run", "20 more were drawn from seed 3")
        assertFailsWith<AssertionError> { run.assertComplete() }
    }

    @Test
    fun aWorldThatIsNotTheSameEachTimeIsAFault() {
        var worlds = 0
        val broken =
            assertFailsWith<OrderBroken> {
                everyOrder {
                    val now = worlds++
                    comes("a") {}
                    comes("b$now") {}
                }
            }
        assertEquals(Search.SAME_ORDER, broken.rule)
    }

    /** One fact held in two places: the copy that is told by a turn of our own is stale between, and one that is told by the peer is not. */
    @Test
    fun aStaleCopyIsNamedWithTheOrderThatShowsIt() {
        fun world(onItsWay: Boolean): OrdersRun =
            everyOrder {
                var engine = false
                var pump = false
                comes("the peer's close arrives") { engine = true }
                comes("the pump's turn", whenever = { engine }) { pump = true }
                oneFact("the peer has closed", onItsWay = { onItsWay && !pump }) {
                    holder("the engine") { engine }
                    holder("the pump") { pump }
                }
            }
        val found = world(onItsWay = false)
        val one = found.disagreements.single()
        assertEquals(listOf("the pump"), one.stale)
        assertEquals(listOf("the peer's close arrives"), one.order)
        assertContains(assertFailsWith<AssertionError> { found.assertOneView() }.message!!, "Stale: the pump")
        world(onItsWay = true).assertOneView()
    }

    /** An order that is left, cut or broken before its end closes its world too: what it holds of memory that others share goes back. */
    @Test
    fun everyWorldThatWasMadeIsClosed() {
        var open = 0

        fun World.holding(broken: Boolean) {
            open++
            val party = party("a party")
            repeat(3) { i -> comes("event $i", party) { } }
            repeat(3) { i -> comes("other $i", party("other party $i")) { } }
            if (broken) always("not yet", party) { false }
            lastly { open-- }
        }
        val run = everyOrder(Effort.Default.withSteps(5).withSamples(3)) { holding(broken = false) }
        assertTrue(run.cut > 0, "$run")
        everyOrder { holding(broken = false) }.assertComplete()
        assertFailsWith<OrderBroken> { everyOrder { holding(broken = true) } }
        assertEquals(0, open)
    }

    @Test
    fun aRuleOfTheMachineIsReportedWithItsOrder() {
        val broken =
            assertFailsWith<OrderBroken> {
                everyOrder { comes("something of ours throws") { throw IllegalStateException("a bug") } }
            }
        assertIs<IllegalStateException>(broken.cause)
        assertEquals("IllegalStateException", broken.rule)
    }
}
