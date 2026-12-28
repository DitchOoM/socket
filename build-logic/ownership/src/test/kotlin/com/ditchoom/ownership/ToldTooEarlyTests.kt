package com.ditchoom.ownership

import kotlin.test.Test

class ToldTooEarlyTests {
    @Test
    fun whatIsWrittenAfterTheWaiterWasToldIsReported() =
        check(
            """
            import java.util.concurrent.atomic.AtomicInteger
            import kotlin.coroutines.Continuation
            import kotlin.coroutines.resume
            import kotlinx.coroutines.*
            @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
            class A(private val told: CompletableDeferred<Int>, private val waiter: Continuation<Unit>) {
                private val state = kotlin.concurrent.atomics.AtomicInt(0)
                private val count = AtomicInteger()
                @Volatile private var over = false
                fun stored() { told.complete(1); state.<!TOLD_TOO_EARLY!>store(1) }
                fun swapped() { waiter.resume(Unit); count.<!TOLD_TOO_EARLY!>compareAndSet(0, 1) }
                fun assigned() { told.completeExceptionally(IllegalStateException()); <!TOLD_TOO_EARLY!>over = true }
                fun whenFirst() { if (!told.complete(1)) return; <!TOLD_TOO_EARLY!>over = true }
                fun atTheEnd() { try { told.complete(1) } finally { <!TOLD_TOO_EARLY!>over = true } }
                fun inABlock() { told.complete(1); run { <!TOLD_TOO_EARLY!>over = true } }
                val stored: () -> Unit = { told.complete(1); <!TOLD_TOO_EARLY!>over = true }
            }
            """,
        )

    @Test
    fun whatIsWrittenBeforeOrAtAnotherTimeIsNot() =
        check(
            """
            import kotlin.coroutines.resume
            import kotlinx.coroutines.*
            import kotlinx.coroutines.flow.MutableStateFlow
            @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
            class A(private val told: CompletableDeferred<Int>) {
                private val state = kotlin.concurrent.atomics.AtomicInt(0)
                private val changes = MutableStateFlow(0)
                @Volatile private var over = false
                private var own = 0
                fun before() { state.store(1); over = true; told.complete(1) }
                fun either(first: Boolean) { if (first) told.complete(1) else over = true }
                fun reads(): Int { told.complete(1); return state.load() }
                fun flow() { told.complete(1); changes.value = 1 }
                fun ownThread() { told.complete(1); own = 1 }
                fun nextTurn() { while (state.load() > 0) { over = true; told.complete(1) } }
                fun later(run: (() -> Unit) -> Unit) { told.complete(1); run { over = true } }
                suspend fun itsOwnWaiter(): Int { told.complete(1); val got = told.await(); over = false; return got }
                suspend fun caught() { told.complete(1); try { told.await() } catch (e: Exception) { over = false; throw e } }
                fun perhaps(waits: List<Int>) { if (waits.any { told.complete(it) }) return; over = true }
                suspend fun parked() { suspendCancellableCoroutine<Unit> { it.resume(Unit) }; over = true }
            }
            """,
        )
}
