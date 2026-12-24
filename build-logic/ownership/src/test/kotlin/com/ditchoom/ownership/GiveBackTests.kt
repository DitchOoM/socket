package com.ditchoom.ownership

import kotlin.test.Test

class GiveBackTests {
    @Test
    fun aReturnThatForgetsIt() =
        check(
            """
            suspend fun a(early: Boolean) {
                val <!NOT_GIVEN_BACK!>link = Link()
                if (early) return
                link.close()
            }
            """,
        )

    @Test
    fun aThrowThatForgetsIt() =
        check(
            """
            suspend fun a(bad: Boolean) {
                val <!NOT_GIVEN_BACK!>link = Link()
                if (bad) throw IllegalStateException()
                link.close()
            }
            """,
        )

    @Test
    fun aCallerCancelledBetweenTheOpenAndTheClose() =
        check(
            """
            suspend fun a() {
                val <!NOT_GIVEN_BACK!>link = dial()
                work()
                link.close()
            }
            suspend fun inItsOwnCall() {
                val <!NOT_GIVEN_BACK!>link = dial()
                link.send(1)
                link.close()
            }
            suspend fun lentAndEndedHere() {
                val <!NOT_GIVEN_BACK!>link = dial()
                greet(link)
                link.close()
            }
            """,
        )

    @Test
    fun aHandlerThatEndsItCoversTheCancellation_andANarrowOneDoesNot() =
        check(
            """
            suspend fun a() {
                val link = dial()
                try { work() } finally { link.close() }
            }
            suspend fun b(): Link {
                val link = dial()
                try { work() } catch (e: Throwable) { link.close(); throw e }
                return link
            }
            suspend fun c(): Link {
                val <!NOT_GIVEN_BACK!>link = dial()
                try { work() } catch (e: java.io.IOException) { link.close(); throw e }
                return link
            }
            """,
        )

    @Test
    fun aHandlerThatTookTheThrowKeepsItFromTheOnesAround() =
        check(
            """
            suspend fun a(): Link =
                try {
                    val link = dial()
                    try { note() } catch (e: Throwable) { link.close(); throw e }
                    link
                } catch (e: Throwable) {
                    throw e
                }
            suspend fun b(all: MutableList<Link>) {
                try {
                    val <!NOT_GIVEN_BACK!>link = Link()
                    note()
                    all += link
                } catch (e: Throwable) {
                    for (one in all) one.close()
                    throw e
                }
            }
            """,
        )

    @Test
    fun whatIsHandedOnIsNotOurs() =
        check(
            """
            class Site { var kept: Link? = null
                suspend fun stored() { val link = dial(); kept = link; work() }
            }
            suspend fun returned(): Link { val link = dial(); note(); return link }
            suspend fun wrapped(): Keeper { val link = dial(); return Keeper(link) }
            suspend fun captured(s: MutableList<suspend () -> Unit>) { val link = dial(); s.add { link.close() }; work() }
            suspend fun cannotTell() { val link = dial(); greet(link); work() }
            suspend fun givenAway() { val link = dial(); take(link); work() }
            suspend fun take(link: Link) {}
            suspend fun runs() { val link = dial(); link.run(); note() }
            suspend fun shielded() { val link = dial(); withContext(NonCancellable) { work(); link.close() } }
            """,
        )

    @Test
    fun whatAnOutcomeGivesItsBlock() =
        check(
            """
            typealias Outcome<T> = com.ditchoom.outcome.Outcome<T>
            suspend fun onlyLookedAt(): Int = tryDial().fold({ <!NOT_GIVEN_BACK!>it -> it.number }, { it })
            suspend fun closed(): Int = tryDial().fold({ val n = it.number; it.close(); n }, { it })
            suspend fun inOneOfTheTwo(how: Outcome<Int>) { val link = Link(); how.fold({ link.close() }, { note() }) }
            suspend fun kept(): Any = tryDial().fold({ Keeper(it) }, { it })
            """,
        )

    @Test
    fun anAnswerNobodySees() =
        check(
            """
            suspend fun a(on: CoroutineDispatcher): Link = <!LOST_ON_CANCEL!>withContext(on) { Link() }
            suspend fun b(on: CoroutineDispatcher) = <!LOST_ON_CANCEL!>withContext(on) { com.ditchoom.outcome.Outcome<Link>(Link()) }
            suspend fun shieldThatRaises(on: CoroutineDispatcher, link: Link) { <!SHIELD_RAISES!>withContext(on + NonCancellable) { link.close() }; note() }
            suspend fun theOtherWayRound(on: CoroutineDispatcher) = <!SHIELD_RAISES!>withContext(NonCancellable + on) { note() }
            suspend fun aShieldAroundIt(on: CoroutineDispatcher) = withContext(NonCancellable) { withContext(on + NonCancellable) { note() } }
            fun aLaunchHasNoWayBack(s: CoroutineScope, on: CoroutineDispatcher) = s.launch(on + NonCancellable) { note() }
            suspend fun c(on: CoroutineDispatcher): Link = <!LOST_ON_CANCEL!>withContext(on + NonCancellable) { Link() }
            suspend fun shielded(on: CoroutineDispatcher): Link = withContext(NonCancellable) { withContext(on) { Link() } }
            suspend fun carried(on: CoroutineDispatcher) = <!LOST_ON_CANCEL!>withContext(on) { Answer(Link()) }
            suspend fun d(on: CoroutineDispatcher): Int = withContext(on) { 1 }
            """,
        )

    @Test
    fun whatAGetterShowsIsNotOurs_unlessWeEndIt() =
        check(
            """
            suspend fun shown(links: List<Link>): Int { val link = links.first(); work(); return link.number }
            suspend fun ended(links: List<Link>) { val <!NOT_GIVEN_BACK!>link = links.first(); work(); link.close() }
            typealias Outcome<T> = com.ditchoom.outcome.Outcome<T>
            fun outOfAnOutcomeWeWereShown(answer: Outcome<Link>): Int = answer.fold({ it.number }, { it })
            """,
        )

    @Test
    fun aGuardThatEndsWhatItsCallerNeverSaw() =
        check(
            """
            suspend fun a(on: CoroutineDispatcher): Link = held { withContext(on) { Link() } }
            suspend fun <T> held(make: suspend () -> T): T = make()
            """,
        )

    @Test
    fun loopsAndFinallyBlocksDoNotConfuseIt() =
        check(
            """
            suspend fun a(times: Int) {
                for (i in 0..times) {
                    val link = dial()
                    try { if (i == 2) return; link.send(i) } finally { link.close() }
                }
            }
            suspend fun b(x: Boolean): Link? {
                val link = Link()
                try { if (x) { link.close(); return null } } finally { note() }
                return link
            }
            """,
        )

    @Test
    fun whatTheGarbageCollectorTakes() =
        check(
            """
            suspend fun a(links: Links) { val <!NOT_GIVEN_BACK!>link = links.link(); work(); link.close() }
            suspend fun b() { val link = collected().link(); work(); link.close() }
            """,
        )

    @Test
    fun aHandlerOutsideAFinallyThatGivesItBack() =
        check(
            """
            suspend fun a() {
                try {
                    val link = dial()
                    try { link.send(1) } finally { link.close() }
                } catch (e: CancellationException) {
                    throw e
                }
            }
            suspend fun b() {
                try {
                    val <!NOT_GIVEN_BACK!>link = dial()
                    try { link.send(1) } finally { note() }
                    link.close()
                } catch (e: CancellationException) {
                    throw e
                }
            }
            """,
        )

    @Test
    fun whatALambdaIsOnlyShown() =
        check(
            """
            fun a(all: Map<Int, Now>) = all.forEach { (key, now) -> if (key == 1) now.end() }
            fun b(one: Pair<Int, Now>, early: Boolean) { val (key, <!NOT_GIVEN_BACK!>now) = one; if (early) return; now.end() }
            """,
        )

    @Test
    fun aTypeAndAFunctionAreKnownByWhatIsAboveThem() =
        check(
            """
            open class Wide { open suspend fun close() {} }
            class Narrow : Link()
            class Pool : Links { override fun link(): Link = Link() }
            suspend fun narrow() = Narrow()
            suspend fun aSubclass(early: Boolean) { val <!NOT_GIVEN_BACK!>link = narrow(); if (early) return; link.close() }
            fun anOverride(pool: Pool) { val <!NOT_GIVEN_BACK!>link = pool.link(); note() }
            suspend fun aSubclassOutOfAnotherCoroutine(on: CoroutineDispatcher) = <!LOST_ON_CANCEL!>withContext(on) { narrow() }
            suspend fun anotherAwait(d: CompletableDeferred<Link>): Link = d.<!LOST_ON_CANCEL!>await()
            suspend fun ended(early: Boolean) { val link = narrow(); try { work() } finally { link.close() } }
            suspend fun noneOfOurs(early: Boolean) { val wide = Wide(); if (early) return; wide.close() }
            suspend fun aClassWithNoName() { val wide = object : Wide() {}; wide.close(); work() }
            """,
        )

    @Test
    fun aCallThatOnlyThrowsAndACheckAreWaysOut() =
        check(
            """
            suspend fun byError(bad: Boolean) { val <!NOT_GIVEN_BACK!>link = Link(); if (bad) error("bad"); link.close() }
            suspend fun byElvis(x: Int?) { val <!NOT_GIVEN_BACK!>link = Link(); val y = x ?: error("none"); link.close() }
            suspend fun byRequire(bad: Boolean) { val <!NOT_GIVEN_BACK!>link = Link(); require(!bad); link.close() }
            suspend fun byCheckNotNull(x: Int?) { val <!NOT_GIVEN_BACK!>link = Link(); checkNotNull(x); link.close() }
            suspend fun before(bad: Boolean) { require(!bad); val link = Link(); link.close() }
            suspend fun closedFirst(bad: Boolean) { val link = Link(); if (bad) { link.close(); error("bad") }; link.close() }
            suspend fun inATry(bad: Boolean) { val link = Link(); try { check(!bad) } finally { link.close() } }
            """,
        )

    @Test
    fun whatThisFunctionCatchesDoesNotLeaveIt() =
        check(
            """
            suspend fun byCatch() { val link = dial(); try { work() } catch (e: Throwable) { note() }; link.close() }
            suspend fun byRunCatching() { val link = dial(); runCatching { work(); error("bad") }; link.close() }
            suspend fun thrown(bad: Boolean) { val link = dial(); try { if (bad) error("bad") } catch (e: Exception) { note() }; link.close() }
            suspend fun thrownOn() { val <!NOT_GIVEN_BACK!>link = dial(); try { work() } catch (e: Throwable) { note(); throw e }; link.close() }
            suspend fun neverClosed() { val <!NOT_GIVEN_BACK!>link = dial(); try { work() } catch (e: Throwable) { note() } }
            suspend fun madeInside() { runCatching { val <!NOT_GIVEN_BACK!>link = dial(); work(); link.close() } }
            suspend fun anotherFailure(bad: Boolean) {
                val <!NOT_GIVEN_BACK!>link = Link()
                try { if (bad) error("bad") } catch (e: CancellationException) { note() }
                link.close()
            }
            """,
        )

    @Test
    fun whatABlockWasShownIsStillHeldOutsideIt() =
        check(
            """
            suspend fun aParameter(on: CoroutineDispatcher, link: Link) = withContext(on) { work(); link }
            suspend fun aField(on: CoroutineDispatcher, keeper: Keeper) = withContext(on) { keeper.link }
            suspend fun early(on: CoroutineDispatcher, keeper: Keeper, a: Boolean) =
                <!LOST_ON_CANCEL!>withContext(on) { if (a) return@withContext dial(); keeper.link }
            suspend fun aLocal(on: CoroutineDispatcher) = <!LOST_ON_CANCEL!>withContext(on) { val link = dial(); link }
            suspend fun aLocalsField(on: CoroutineDispatcher) = <!LOST_ON_CANCEL!>withContext(on) { val keeper = Keeper(dial()); keeper.link }
            suspend fun aShieldByAnotherName(): Link { val shield = NonCancellable; return withContext(shield) { dial() } }
            suspend fun thoughtOf(d: Deferred<Link>): Link = try { d.await() } catch (e: CancellationException) { note(); throw e }
            suspend fun onlyThrownOn(d: Deferred<Link>): Link = try { d.<!LOST_ON_CANCEL!>await() } catch (e: CancellationException) { throw e }
            """,
        )

    @Test
    fun aChannelSaysWhatBecomesOfWhatNobodyGot() =
        check(
            """
            fun left() = kotlinx.coroutines.channels.<!UNDELIVERED_ELEMENT!>Channel<Link>(8)
            fun inferred(): kotlinx.coroutines.channels.Channel<com.ditchoom.outcome.Outcome<Link>> = kotlinx.coroutines.channels.<!UNDELIVERED_ELEMENT!>Channel()
            fun ended() = kotlinx.coroutines.channels.Channel<Now>(8) { it.end() }
            fun byName() = kotlinx.coroutines.channels.Channel<Now>(onUndeliveredElement = Now::end)
            fun ofNothingOwned() = kotlinx.coroutines.channels.Channel<Int>(8)
            """,
        )

    @Test
    fun aFlowDoesNotEmitWhatItTookFromAChannel() =
        check(
            """
            fun looped(links: kotlinx.coroutines.channels.Channel<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { for (link in links) emit(link) }
            fun received(links: kotlinx.coroutines.channels.ReceiveChannel<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { while (true) emit(Answer(links.receive())) }
            fun tried(links: kotlinx.coroutines.channels.Channel<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { links.tryReceive().getOrNull()?.let { emit(it) } }
            fun ours(links: Arrived<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { emit(links.take()) }
            suspend fun kotlinx.coroutines.flow.FlowCollector<Link>.handOn(link: Link) = try { emit(link) } catch (e: Throwable) { link.close(); throw e }
            fun handedOn(links: kotlinx.coroutines.channels.Channel<Link>) = kotlinx.coroutines.flow.flow<Link> { for (link in links) handOn(link) }
            suspend fun next(links: Arrived<Link>): Link { note(); return links.take() }
            suspend fun nextButOne(links: Arrived<Link>): Answer = Answer(next(links))
            fun byItsOwnFunction(links: Arrived<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { while (true) emit(next(links)) }
            fun twoFunctionsDown(links: Arrived<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { while (true) emit(nextButOne(links)) }
            suspend fun renewed(links: Arrived<Link>): Link { val old = links.take(); try { old.send(1) } finally { old.close() }; return dial() }
            suspend fun closedIfItFails(links: Arrived<Link>): Link { val link = links.take(); try { link.send(1) } catch (e: Throwable) { link.close(); throw e }; return link }
            suspend fun firstOf(links: kotlinx.coroutines.channels.Channel<Link>): Link { for (link in links) return link; return dial() }
            suspend fun wrapped(links: Arrived<Link>): Answer { val link = links.take(); val answer = Answer(link); return answer }
            fun ofSomethingNew(links: Arrived<Link>) = kotlinx.coroutines.flow.flow { while (true) emit(renewed(links)) }
            fun ofOneThatPassed(links: Arrived<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { while (true) emit(closedIfItFails(links)) }
            fun ofTheFirst(links: kotlinx.coroutines.channels.Channel<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { emit(firstOf(links)) }
            fun ofAWrappedOne(links: Arrived<Link>) = kotlinx.coroutines.flow.<!FLOW_OF_TAKEN!>flow { emit(wrapped(links)) }
            suspend fun again(times: Int): Link = if (times == 0) dial() else again(times - 1)
            fun ofAFunctionThatCallsItself() = kotlinx.coroutines.flow.flow { emit(again(3)) }
            fun ofNothingOwned(numbers: kotlinx.coroutines.channels.Channel<Int>) = kotlinx.coroutines.flow.flow { for (number in numbers) emit(number) }
            fun made() = kotlinx.coroutines.flow.flow { emit(dial()) }
            fun toldWhen(news: kotlinx.coroutines.channels.Channel<Unit>) = kotlinx.coroutines.flow.flow { for (one in news) emit(dial()) }
            """,
        )

    @Test
    fun whoeverMakesAnUnclaimedEmptiesIt() =
        check(
            """
            class Left { val links = com.ditchoom.io.<!UNDRAINED!>Unclaimed<Link>(); suspend fun next() = links.take() }
            fun leftInAFunction() { val links = com.ditchoom.io.<!UNDRAINED!>Unclaimed<Link>(); links.offer(Link()) }
            class Emptied { private val links = com.ditchoom.io.Unclaimed<Now>(); fun end() { while (links.poll({ it.end(); true }, { false })) Unit } }
            fun emptiedLater(): () -> Unit { val links = com.ditchoom.io.Unclaimed<Now>(); return { while (links.poll({ it.end(); true }, { false })) Unit } }
            class EmptiedByNext { private val links = com.ditchoom.io.Unclaimed<Now>(); suspend fun end() { while (true) links.next({ it.end() }, { return }) } }
            class EmptiedByABreak { private val links = com.ditchoom.io.Unclaimed<Now>(); suspend fun end() { while (true) links.next({ it.end() }) { break } } }
            class OnlyOneByNext { private val links = com.ditchoom.io.<!UNDRAINED!>Unclaimed<Now>(); suspend fun end() = links.next({ it.end() }, { }) }
            fun com.ditchoom.io.Unclaimed<Now>.endAll() { while (poll({ it.end(); true }, { false })) Unit }
            fun endThem(links: com.ditchoom.io.Unclaimed<Now>) = links.endAll()
            fun countThem(links: com.ditchoom.io.Unclaimed<Now>) = links.hashCode()
            class EmptiedByAnExtension { private val links = com.ditchoom.io.Unclaimed<Now>(); fun end() = links.endAll() }
            class EmptiedTwoFunctionsDown { private val links = com.ditchoom.io.Unclaimed<Now>(); fun end() = endThem(links) }
            class OnlyCounted { private val links = com.ditchoom.io.<!UNDRAINED!>Unclaimed<Now>(); fun end() = countThem(links) }
            class OneOfTwo {
                private val links = com.ditchoom.io.Unclaimed<Now>()
                private val others = com.ditchoom.io.<!UNDRAINED!>Unclaimed<Now>()
                fun end() = links.endAll()
            }
            class OfWhatOnlyCarries { val answers = com.ditchoom.io.Unclaimed<Answer>() }
            class OfNothingOwned { val numbers = com.ditchoom.io.Unclaimed<Int>() }
            """,
        )
}
