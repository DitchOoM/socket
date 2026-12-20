package com.ditchoom.http.testkit

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.app.AppProblem
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.CallSlot
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds

/** What asking the pool for a call answered. */
@ExperimentalHttpApi
internal sealed interface Taken {
    /** The recorded [exchange] answers the call. */
    class Hit(
        val exchange: HttpExchange,
    ) : Taken

    /** No recorded call fits: the test fails with [problem]. */
    class Miss(
        val problem: AppProblem.UnknownCall,
    ) : Taken
}

/** The recorded exchanges of one host, and which of them the app has asked for. */
@OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, ExperimentalHttpApi::class)
internal class ExchangePool(
    val authority: String,
    private val exchanges: List<HttpExchange>,
    private val matching: HttpMatching,
    private val repeats: Repeats,
    private val order: CallOrder,
    private val run: AppReplay,
) {
    private val slots: List<CallSlot> = exchanges.map { run.ledger.expect("$authority ${it.request.line()}") }
    private val used = AtomicReference<Set<Int>>(emptySet())

    /** The recorded call that answers [asked], or why none does. Marks it asked. */
    fun take(asked: RecordedHttpRequest): Taken {
        val equal = exchanges.filter { matching.differences(asked, it.request).isEmpty() }
        val was = used.load()
        val free = equal.filter { it.number !in was }
        val next = exchanges.filter { it.number !in was }.take(1)
        val chosen =
            when (order) {
                CallOrder.Free -> free.maxByOrNull { matching.likeness(asked, it.request) }
                CallOrder.AsRecorded -> free.firstOrNull { next.isNotEmpty() && it === next.first() }
            }
        if (chosen != null) {
            claim(chosen.number)
            return Taken.Hit(chosen)
        }
        if (equal.isNotEmpty() && repeats == Repeats.LastAnswer && order == CallOrder.Free) {
            val last = equal.last()
            return Taken.Hit(last)
        }
        return Taken.Miss(missed(asked, equal, next))
    }

    /** The app's call [number] was cut by the network before its answer arrived: it is the recorded call that answers the call again. */
    fun giveBack(number: Int) {
        while (true) {
            val was = used.load()
            if (number !in was || used.compareAndSet(was, was - number)) break
        }
    }

    private fun claim(number: Int) {
        while (true) {
            val was = used.load()
            if (used.compareAndSet(was, was + number)) break
        }
        slots[exchanges.indexOfFirst { it.number == number }].made()
    }

    private fun missed(
        asked: RecordedHttpRequest,
        equal: List<HttpExchange>,
        next: List<HttpExchange>,
    ): AppProblem.UnknownCall {
        val number = run.ledger.nextNumber()
        val at = run.testScheduler.currentTime.milliseconds
        val line = "$authority ${asked.line()}"
        val pending = run.ledger.notYetAsked()
        if (equal.isNotEmpty() ||
            (order == CallOrder.AsRecorded && next.isNotEmpty() && matching.differences(asked, next.first().request).isEmpty())
        ) {
            // The call is recorded, and this is one time too many, or it came before an earlier call the recording makes first.
            val one = if (equal.isNotEmpty()) equal.last() else next.first()
            val why =
                if (equal.isNotEmpty() && repeats == Repeats.Recorded) {
                    "recorded ${equal.size} time(s), asked once more"
                } else {
                    "recorded after \"${next.joinToString { it.request.line() }}\", which the app has not made yet"
                }
            return AppProblem.UnknownCall(line, number, at, "$authority ${one.request.line()}", listOf(why), pending)
        }
        val nearest = exchanges.minByOrNull { matching.differences(asked, it.request).size }
        return if (nearest == null) {
            AppProblem.UnknownCall(line, number, at, "", emptyList(), pending)
        } else {
            AppProblem.UnknownCall(
                line,
                number,
                at,
                "$authority ${nearest.request.line()}",
                matching.differences(asked, nearest.request),
                pending,
            )
        }
    }
}
