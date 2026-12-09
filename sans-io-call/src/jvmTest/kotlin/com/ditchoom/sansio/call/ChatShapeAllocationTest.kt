@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The chat shape's allocation (a producer sends a short message, a consumer receives it, both really suspend until the
 * link completes them): bytes per message, measured on one thread with the link's completion stepped by hand, the
 * smallest of [ROUNDS] rounds. Run also with `-XX:TieredStopAtLevel=1`.
 */
class ChatShapeAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Slot<T> {
        var waiting: CancellableContinuation<T>? = null

        fun complete(value: T) {
            val c = waiting!!
            waiting = null
            c.resumeWith(Result.success(value))
        }
    }

    private class OutcomeSend(
        val slot: Slot<Outcome<Unit>>,
    ) : SendStream<String> {
        override suspend fun send(value: String): Outcome<Unit> = suspendCancellableCoroutine { c -> slot.waiting = c }

        override suspend fun finish(trailers: Fields): Outcome<Unit> = Outcome.Ok

        override val state: StateFlow<StreamState> = MutableStateFlow(StreamState.Open)
    }

    private class OutcomeReceive(
        val slot: Slot<Outcome<Unit>>,
    ) : ReceiveStream<String> {
        override val state: StateFlow<StreamState> = MutableStateFlow(StreamState.Open)

        override suspend fun receiveEach(each: FlowCollector<String>): End = End.WeFinished

        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> receive(block: suspend (String) -> R): Outcome<R> =
            suspendCancellableCoroutine<Outcome<R>> { c -> slot.waiting = c as CancellableContinuation<Outcome<Unit>> }
    }

    /** The continuation held as it arrives: no CancellableContinuationImpl, the tail of the call is the suspension. */
    private class Holder<T> {
        var waiting: Continuation<T>? = null

        fun complete(value: T) {
            val c = waiting!!
            waiting = null
            c.resumeWith(Result.success(value))
        }
    }

    private class RawSend(
        val slot: Holder<Outcome<Unit>>,
    ) {
        suspend fun send(value: String): Outcome<Unit> =
            suspendCoroutineUninterceptedOrReturn { c ->
                slot.waiting = c
                COROUTINE_SUSPENDED
            }
    }

    private class RawReceive(
        val slot: Holder<Outcome<Unit>>,
    ) {
        suspend fun <R> receive(block: suspend (String) -> R): Outcome<R> =
            suspendCoroutineUninterceptedOrReturn { c ->
                @Suppress("UNCHECKED_CAST")
                slot.waiting = c as Continuation<Outcome<Unit>>
                COROUTINE_SUSPENDED
            }
    }

    private class CallSend(
        val slot: Slot<CallResult<Unit>>,
    ) {
        suspend fun send(value: String): CallResult<Unit> = suspendCancellableCoroutine { c -> slot.waiting = c }
    }

    private class CallReceive(
        val slot: Slot<CallResult<Unit>>,
    ) {
        suspend fun receive(block: suspend (String) -> Unit): CallResult<Unit> = suspendCancellableCoroutine { c -> slot.waiting = c }
    }

    /** Starts [loop] as a coroutine with no dispatcher: the link's completion resumes it inline. */
    private fun start(loop: suspend () -> Unit) {
        loop.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
    }

    /** B/message of the loops started by [begin], [completeSend] and [completeReceive] standing in for the link. */
    private fun measure(
        sends: Boolean,
        receives: Boolean,
        completeSend: () -> Unit,
        completeReceive: () -> Unit,
    ): Long {
        var best = Long.MAX_VALUE
        repeat(WARMUPS + ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            for (i in 0 until MESSAGES) {
                if (sends) completeSend()
                if (receives) completeReceive()
            }
            best = minOf(best, (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before) / MESSAGES)
        }
        return best
    }

    private fun outcome(
        sends: Boolean,
        receives: Boolean,
    ): Long {
        val s = Slot<Outcome<Unit>>()
        val r = Slot<Outcome<Unit>>()
        val out = OutcomeSend(s)
        val recv = OutcomeReceive(r)
        var sink = 0
        var running = true
        if (sends) {
            start {
                while (running) sink += out.send(TEXT).fold({ 1 }, { 0 })
            }
        }
        if (receives) {
            start {
                while (running) sink += recv.receive { }.fold({ 1 }, { 0 })
            }
        }
        val best = measure(sends, receives, { s.complete(Outcome.Ok) }, { r.complete(Outcome.Ok) })
        running = false
        check(sink > 0)
        return best
    }

    private fun raw(
        sends: Boolean,
        receives: Boolean,
    ): Long {
        val s = Holder<Outcome<Unit>>()
        val r = Holder<Outcome<Unit>>()
        val out = RawSend(s)
        val recv = RawReceive(r)
        var sink = 0
        var running = true
        if (sends) {
            start {
                while (running) sink += out.send(TEXT).fold({ 1 }, { 0 })
            }
        }
        if (receives) {
            start {
                while (running) sink += recv.receive { }.fold({ 1 }, { 0 })
            }
        }
        val best = measure(sends, receives, { s.complete(Outcome.Ok) }, { r.complete(Outcome.Ok) })
        running = false
        check(sink > 0)
        return best
    }

    private val sharedOk: Any = Outcome.Ok

    /** As [raw] and [outcome], the link resuming with the one box of the shared success. */
    private fun shared(
        sends: Boolean,
        receives: Boolean,
        cancellable: Boolean,
    ): Long {
        val s = if (cancellable) Slot<Outcome<Unit>>() else null
        val r = if (cancellable) Slot<Outcome<Unit>>() else null
        val hs = Holder<Outcome<Unit>>()
        val hr = Holder<Outcome<Unit>>()
        val out = if (cancellable) OutcomeSend(s!!) else null
        val recv = if (cancellable) OutcomeReceive(r!!) else null
        val rawOut = RawSend(hs)
        val rawRecv = RawReceive(hr)
        var sink = 0
        var running = true
        if (sends) {
            start {
                while (running) sink += (if (cancellable) out!!.send(TEXT) else rawOut.send(TEXT)).fold({ 1 }, { 0 })
            }
        }
        if (receives) {
            start {
                while (running) sink += (if (cancellable) recv!!.receive { } else rawRecv.receive { }).fold({ 1 }, { 0 })
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun finish(c: Continuation<*>?) = (c as Continuation<Any?>).resumeWith(Result.success(sharedOk))
        val best =
            measure(
                sends,
                receives,
                { if (cancellable) finish(s!!.waiting.also { s.waiting = null }) else finish(hs.waiting.also { hs.waiting = null }) },
                { if (cancellable) finish(r!!.waiting.also { r.waiting = null }) else finish(hr.waiting.also { hr.waiting = null }) },
            )
        running = false
        check(sink > 0)
        return best
    }

    private class RawCallSend(
        val slot: Holder<CallResult<Unit>>,
    ) {
        suspend fun send(value: String): CallResult<Unit> =
            suspendCoroutineUninterceptedOrReturn { c ->
                slot.waiting = c
                COROUTINE_SUSPENDED
            }
    }

    private fun rawCall(): Long {
        val s = Holder<CallResult<Unit>>()
        val out = RawCallSend(s)
        var sink = 0
        var running = true
        start {
            while (running) sink += out.send(TEXT).fold({ 1 }, { 0 })
        }
        val best = measure(true, false, { s.complete(CallResult.ok(Unit)) }, {})
        running = false
        check(sink > 0)
        return best
    }

    private fun callResult(
        sends: Boolean,
        receives: Boolean,
    ): Long {
        val s = Slot<CallResult<Unit>>()
        val r = Slot<CallResult<Unit>>()
        val out = CallSend(s)
        val recv = CallReceive(r)
        var sink = 0
        var running = true
        if (sends) {
            start {
                while (running) sink += out.send(TEXT).fold({ 1 }, { 0 })
            }
        }
        if (receives) {
            start {
                while (running) sink += recv.receive { }.fold({ 1 }, { 0 })
            }
        }
        val best = measure(sends, receives, { s.complete(CallResult.ok(Unit)) }, { r.complete(CallResult.ok(Unit)) })
        running = false
        check(sink > 0)
        return best
    }

    /**
     * Where a suspending call's bytes go (JFR allocation samples, JDK 25 C2 and C1): the continuation
     * `suspendCancellableCoroutine` makes (48 B), the frame the compiler gives a suspend function that returns a value
     * class and so cannot tail-call (56 B), the box the link's completion makes of the outcome it resumes with (16 B,
     * accepted; none when it resumes with one shared box), and on a `receive` the caller's `suspend` lambda (32 B).
     * `CallResult`, a class, is a tail call: only the continuation. No class of this library is in that list: they are
     * what an implementer of [SendStream] and [ReceiveStream] writes; [BodyStream]-style holders skip the 48.
     */
    @Test
    fun aSuspendingSendAndReceiveCostWhatTheirImplementerWritesAndNoMoreThanToday() {
        val rounds =
            List(2) {
                val o = Triple(outcome(true, false), outcome(false, true), outcome(true, true))
                val c = Triple(callResult(true, false), callResult(false, true), callResult(true, true))
                val w = Triple(raw(true, false), raw(false, true), raw(true, true))
                println("CHAT B/message (${jit()}) [send, receive, both]: outcome $o callresult $c rawholder $w")
                println(
                    "CHAT shared-box B/message [send, receive, both]: cancellable " +
                        "${Triple(shared(true, false, true), shared(false, true, true), shared(true, true, true))} rawholder " +
                        "${Triple(shared(true, false, false), shared(false, true, false), shared(true, true, false))}",
                )
                val rc = rawCall()
                println("CHAT raw-holder CallResult send: $rc B")
                listOf(o, c, w).map { it } to rc
            }
        val (o, c, w) = rounds.map { it.first }.minByOrNull { it[0].third }!!
        assertTrue(o.first <= 128 && o.second <= 160 && o.third <= 288, "Outcome streams: $o")
        assertTrue(c.first <= 56 && c.second <= 88 && c.third <= 144, "CallResult streams: $c")
        assertTrue(w.first <= 80 && w.second <= 112 && w.third <= 192, "Outcome, one held continuation: $w")
        assertTrue(rounds.minOf { it.second } <= 8, "a CallResult send on a held continuation is a tail call")
    }

    private fun jit(): String =
        if (ManagementFactory.getRuntimeMXBean().inputArguments.any { it.startsWith("-XX:TieredStopAtLevel=1") }) "C1" else "C2"

    private companion object {
        const val TEXT = "0123456789012345678901234567890123456789012345678901234567890123"
        const val MESSAGES = 50_000
        const val ROUNDS = 8
        const val WARMUPS = 12
    }
}
