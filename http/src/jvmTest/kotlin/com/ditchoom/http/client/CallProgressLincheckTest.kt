package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.outcome.End
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.testkit.VirtualClock
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * The connection's thread and the caller's change one call together, model checked: the callback never runs twice at a time, is told exactly one
 * end, and once both are done the last thing it was told is what the call is.
 */
class CallProgressModel {
    private val inside = AtomicInteger(0)
    private val broken = AtomicInteger(0)
    private val ends = AtomicInteger(0)

    @Volatile
    private var last: CallState = CallState.Queued.ForApp
    private val counts = CallMeter()
    private val call =
        CallProgress(
            VirtualClock(),
            { _, state ->
                if (inside.incrementAndGet() != 1) broken.incrementAndGet()
                last = state
                if (state is CallState.Ended) ends.incrementAndGet()
                inside.decrementAndGet()
            },
            counts.upload,
            counts.download,
        ).also {
            it.begins()
            it.placed(HttpVersion.Http2, streams = true, sends = true)
        }

    @Operation(runOnce = true)
    fun started() = call.started(1, sends = true)

    @Operation(runOnce = true)
    fun head() = call.head(1, stops = false)

    @Operation(runOnce = true)
    fun requestLeft() = call.requestLeft(1)

    @Operation(runOnce = true)
    fun cancelled() = call.cancelled()

    @Operation(runOnce = true)
    fun answered() = call.answered(HttpResult.Success("", Status.Ok))

    @Validate
    fun isTold() {
        check(broken.get() == 0) { "two at a time" }
        val now = call.state
        check(last::class == now::class) { "told $last, is $now" }
        check(ends.get() == if (now is CallState.Ended) 1 else 0) { "${ends.get()} ends told, is $now" }
    }
}

/**
 * The counters of a call that two write: the lane of an attempt its interceptor left, still in its last event, and the one that carries the call
 * now, or its caller, who ends them. The callback never runs twice at a time, no byte is lost before the end, and the end is told once and last.
 */
class CallMeterModel {
    private val inside = AtomicInteger(0)
    private val broken = AtomicInteger(0)
    private val ends = AtomicInteger(0)
    private val given = AtomicInteger(0)

    @Volatile
    private var last = 0L
    private val counts =
        CallMeter().also { meter ->
            meter.download
                .onChange {
                    if (inside.incrementAndGet() != 1) broken.incrementAndGet()
                    if (ends.get() != 0) broken.incrementAndGet()
                    last = it.received.inWholeBytes
                    if (it.state is TransferState.Over) ends.incrementAndGet()
                    inside.decrementAndGet()
                }.let { }
        }

    @Operation(runOnce = true)
    fun left() = moved(1)

    @Operation(runOnce = true)
    fun carries() = moved(2)

    @Operation(runOnce = true)
    fun carriesMore() = moved(4)

    @Operation(runOnce = true)
    fun over() = counts.over(End.WeFinished)

    private fun moved(bytes: Int) {
        counts.received(bytes.toLong())
        given.addAndGet(bytes)
    }

    @Validate
    fun isTold() {
        check(broken.get() == 0) { "two at a time, or one after the end" }
        val received = counts.download.received.inWholeBytes
        check(last == received) { "told $last of $received" }
        val isOver = counts.download.state is TransferState.Over
        check(ends.get() == if (isOver) 1 else 0) { "${ends.get()} ends" }
        check(isOver || received == given.get().toLong()) { "$received of ${given.get()}" }
    }
}

class CallProgressLincheckTest {
    @Test
    fun twoWhoWriteTheCountersOfACallTakeTurns() =
        ModelCheckingOptions()
            .iterations(40)
            .invocationsPerIteration(2_000)
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .check(CallMeterModel::class.java)

    @Test
    fun aCallIsToldOneAtATimeAndItsEndOnce() =
        ModelCheckingOptions()
            .iterations(40)
            .invocationsPerIteration(2_000)
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            // The order of the changes is what differs between runs, not what an operation answers.
            .check(CallProgressModel::class.java)
}
