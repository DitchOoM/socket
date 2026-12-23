package com.ditchoom.ownership

import kotlin.test.Test

class LaunchTests {
    @Test
    fun workThatOwesAnEndOnAScopeFromOutside() =
        check(
            """
            class Pool(private val anything: CoroutineScope) {
                val up = CompletableDeferred<Int>()
                fun byFinally() = anything.<!LAUNCH_WITHOUT_END!>launch { try { work() } finally { note() } }
                fun byAnswer() = anything.<!LAUNCH_WITHOUT_END!>async { up.complete(1) }
                fun byWhatItCalls() = anything.<!LAUNCH_WITHOUT_END!>launch { run() }
                private suspend fun run() { try { work() } finally { note() } }
            }
            fun CoroutineScope.onItself(link: Link) = <!LAUNCH_WITHOUT_END!>launch { link.close() }
            suspend fun fromInside(s: CoroutineScope) = coroutineScope { s.<!LAUNCH_WITHOUT_END!>launch { try { work() } finally { note() } } }
            """,
        )

    @Test
    fun aStartThatAlwaysRunsAndWorkThatOwesNothing() =
        check(
            """
            fun a(s: CoroutineScope) = s.launch(start = CoroutineStart.<!ATOMIC_START!>ATOMIC) { try { work() } finally { note() } }
            fun b(s: CoroutineScope) = s.launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { try { work() } finally { note() } }
            fun c(s: CoroutineScope) = s.launch { note() }
            @OptIn(DelicateCoroutinesApi::class) fun onAScopeThatIsNeverOver() = GlobalScope.launch { try { work() } finally { note() } }
            fun timer(s: CoroutineScope, late: CompletableDeferred<Int>) = s.launch { delay(1); late.complete(1) }
            fun ofAFunctionInTheMiddle(s: CoroutineScope) = s.launch { note(); d() }
            private suspend fun d() { try { work() } finally { note() } }
            """,
        )

    @Test
    fun anAtomicStartHasOnePlace() =
        check(
            """
            class Allowed { fun start(s: CoroutineScope) = s.launch(start = CoroutineStart.ATOMIC) { note() } }
            fun byHand(s: CoroutineScope) = s.async(Dispatchers.Default, CoroutineStart.<!ATOMIC_START!>ATOMIC) { 1 }
            fun kept(): CoroutineStart = CoroutineStart.<!ATOMIC_START!>ATOMIC
            @Suppress("ATOMIC_START") fun suppressed(s: CoroutineScope) = s.launch(start = CoroutineStart.ATOMIC) { note() }
            fun another(s: CoroutineScope) = s.launch(start = CoroutineStart.UNDISPATCHED) { note() }
            """,
        )

    @Test
    fun workThatEndsWhatItMade() =
        check(
            """
            fun a(s: CoroutineScope) = s.launch { val link = dial(); link.close() }
            fun b(s: CoroutineScope, links: Links) = s.launch { links.link().close() }
            fun ofSomebodyElse(s: CoroutineScope, all: ArrayDeque<Link>) = s.<!LAUNCH_WITHOUT_END!>launch { val link = all.removeFirst(); link.close() }
            fun byAnotherName(s: CoroutineScope, keeper: Keeper) = s.<!LAUNCH_WITHOUT_END!>launch { val link = keeper.link; link.close() }
            """,
        )

    @Test
    fun aChildOfAScopeOfThisFunction() =
        check(
            """
            suspend fun a() = coroutineScope {
                launch { launch { try { work() } finally { note() } } }
                listOf(1).forEach { launch { try { work() } finally { note() } } }
            }
            """,
        )

    @Test
    fun aLaunchThatIsNoCoroutineAndAnAllowedPlace() =
        check(
            """
            class Lane { fun launch(op: () -> Unit) = op() }
            fun a(lane: Lane) = lane.launch { try { note() } finally { note() } }
            class Allowed { fun start(s: CoroutineScope) = s.launch { try { work() } finally { note() } } }
            @Suppress("LAUNCH_WITHOUT_END") fun b(s: CoroutineScope) = s.launch { try { work() } finally { note() } }
            """,
        )
}
