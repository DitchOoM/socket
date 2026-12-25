@file:OptIn(ExperimentalIoApi::class, ExperimentalCoroutinesApi::class, InternalIoApi::class)

package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Unclaimed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What the model's read gets wrong, or nothing. */
internal enum class Flaw {
    None,

    /** The old shape: every piece that arrives starts the wait again. */
    RestartsWithEveryPiece,

    /** Every frame that carried nothing starts the wait again. */
    RestartsWithEveryEmptyFrame,

    /** A wait that is cancelled drops what it held. */
    LosesWhatWasHeldOnCancel,

    /** A wait whose deadline passes drops what it held. */
    LosesWhatWasHeldOnDeadline,

    /** A zero deadline passes before it looks at what is there. */
    LooksAtTheClockBeforeWhatIsThere,

    /** A byte due in the instant of the deadline is too late. */
    DeadlineBeforeTheByte,

    /** A read that waits for the last byte answers with what it has. */
    AnswersWithAPart,
}

/**
 * A made-up protocol: frames of a type byte, a length byte and the payload. Type 0 is data (what a read is for), type 1 carries nothing.
 * Its read has [flaw].
 */
internal class ModelWait(
    private val flaw: Flaw,
    override val rule: WaitRule = WaitRule.OneEndInAll,
    override val documented: Documented = Documented.Stated("the model", "a read waits one end in all"),
    override val notApplicable: Map<WaitScenario, String> = emptyMap(),
    override val deviations: Map<WaitScenario, Deviation> = emptyMap(),
    override val tie: Tie = Tie.BytesFirst,
) : WaitSubject {
    override val name = "model $flaw"
    override val readsStop = ReadsStop.Cannot("a model of a wait, not a protocol: it has no side that reads")
    override val wire =
        WaitWire(
            answer = listOf(0, 3, 0x61, 0x62, 0x63),
            content = listOf(0x61, 0x62, 0x63),
            contentFrom = 2,
            nothing = mapOf("empty frame" to listOf(1, 0), "unknown frame" to listOf(1, 2, 9, 9)),
        )

    override fun TestScope.open(script: PeerScript): WaitReader {
        val arrivals = Unclaimed<List<Int>>()
        script.playInto(this) { arrivals.offer(it) }
        return Reader(this, arrivals)
    }

    private inner class Reader(
        private val scope: TestScope,
        private val arrivals: Unclaimed<List<Int>>,
    ) : WaitReader {
        private var held = ArrayList<Int>()

        private fun now() = scope.testScheduler.currentTime.milliseconds

        /** Takes the first whole frame of [held]: its payload for a data frame, an empty list for one that carries nothing, null for none. */
        private fun frame(partsToo: Boolean): List<Int>? {
            if (held.size < 2) return null
            val length = held[1]
            if (held.size <
                2 + length
            ) {
                return if (partsToo && held[0] == 0 && held.size > 2) held.drop(2).also { held = ArrayList() } else null
            }
            val type = held[0]
            val payload = held.subList(2, 2 + length).toList()
            held = ArrayList(held.drop(2 + length))
            return if (type == 0) payload else emptyList()
        }

        override suspend fun read(deadline: Duration): WaitAnswer {
            if (flaw == Flaw.LooksAtTheClockBeforeWhatIsThere && deadline == Duration.ZERO) return WaitAnswer.Passed
            var end = now() + deadline
            try {
                while (true) {
                    while (true) {
                        val frame = frame(partsToo = false) ?: break
                        if (frame.isNotEmpty()) return WaitAnswer.Answered(frame)
                        if (flaw == Flaw.RestartsWithEveryEmptyFrame) end = now() + deadline
                    }
                    arrivals.poll({ it }, { null })?.let {
                        held.addAll(it)
                        if (flaw == Flaw.RestartsWithEveryPiece) end = now() + deadline
                        continue
                    }
                    val left = end - now()
                    // The limit is around the wait alone: one around the taking would drop what was taken as the time ran out.
                    val ready = left.isPositive() && withTimeoutOrNull(left) { arrivals.awaitReady() } != null
                    if (!ready && flaw != Flaw.DeadlineBeforeTheByte) repeat(3) { yield() }
                    val got = if (ready || flaw != Flaw.DeadlineBeforeTheByte) arrivals.poll({ it }, { null }) else null
                    if (got == null) {
                        if (flaw == Flaw.AnswersWithAPart) frame(partsToo = true)?.let { return WaitAnswer.Answered(it) }
                        if (flaw == Flaw.LosesWhatWasHeldOnDeadline) held = ArrayList()
                        return WaitAnswer.Passed
                    }
                    held.addAll(got)
                    if (flaw == Flaw.RestartsWithEveryPiece) end = now() + deadline
                }
            } catch (cancelled: CancellationException) {
                if (flaw == Flaw.LosesWhatWasHeldOnCancel) held = ArrayList()
                throw cancelled
            }
        }
    }
}
