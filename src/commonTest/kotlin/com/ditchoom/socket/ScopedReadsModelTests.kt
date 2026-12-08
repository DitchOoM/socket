package com.ditchoom.socket

import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Random messages, cut into random chunks that arrive at random times, taken by a random mix of every way to take them:
 * reads that use all, some or none of what they get, skips, copies, receives, the deprecated read, blocks that throw, waits
 * cut short by a deadline or a cancel. Every byte is seen exactly once, in order, and no block that used nothing runs again
 * on the same bytes.
 */
@OptIn(InternalSocketApi::class)
internal abstract class ScopedReadsModelTests(
    private val newRig: () -> LinkRig,
) {
    @Test
    fun everyByteIsSeenOnceAndInOrder() =
        runTest {
            val taken = mutableMapOf<Take, Int>()
            for (seed in 0 until SEEDS) {
                try {
                    Run(Random(seed), this, newRig()).check(taken)
                } catch (failed: Throwable) {
                    throw AssertionError("seed $seed: $failed", failed)
                }
            }
            assertEquals(Take.entries.toSet(), taken.keys, "every way was taken: $taken")
        }

    private enum class Take { Read, ReadNone, ReadAtLeast, Skip, Copy, Receive, Owned, Throw, Deadline, Cancel, CancelReceive }

    private class Run(
        private val random: Random,
        private val scope: TestScope,
        private val rig: LinkRig,
    ) {
        private val frames = List(random.nextInt(1, 12)) { framed("m".repeat(random.nextInt(40)) + it) }
        private val wire = frames.joinToString("")
        private val starts = frames.runningFold(0) { at, frame -> at + frame.length }
        private val link = rig.link

        /** Bytes of [wire] seen so far. */
        private var at = 0

        /** Bytes the last block left without using any; 0 once some were. */
        private var ignored = 0
        private var ended = false

        suspend fun check(taken: MutableMap<Take, Int>) {
            val feeding = scope.launch { feed() }
            var steps = 0
            while (at < wire.length) {
                check(steps++ < MOST_STEPS) { "stuck at $at of ${wire.length}" }
                val take = Take.entries.random(random)
                if (step(take)) taken[take] = (taken[take] ?: 0) + 1
            }
            feeding.join()
            assertEquals(End.PeerFinished, link.read { error("more than was sent") }.failure())
            assertEquals(wire.length, at)
        }

        private suspend fun feed() {
            var sent = 0
            while (sent < wire.length) {
                if (random.nextInt(3) > 0) delay(random.nextLong(0, 4))
                val size = random.nextInt(1, minOf(CHUNK, wire.length - sent) + 1)
                rig.send(wire.substring(sent, sent + size))
                sent += size
            }
            delay(random.nextLong(0, 4))
            ended = true
            rig.end(ReadResult.End)
        }

        private fun <R> com.ditchoom.outcome.Outcome<R>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

        /** The block's bytes are the next ones, and new when the last block used none. */
        private fun look(
            bytes: Lent,
            atLeast: Int = 1,
        ) {
            assertTrue(bytes.remaining >= atLeast)
            assertTrue(bytes.remaining > ignored || ended, "run again on the same ${bytes.remaining} bytes")
            for (i in 0 until bytes.remaining) assertEquals(wire[at + i].code, bytes[i].toInt() and 0xFF, "byte ${at + i}")
        }

        private fun used(
            count: Int,
            of: Int,
        ) {
            at += count
            ignored = if (count == 0) of else 0
        }

        private fun use(
            bytes: Lent,
            count: Int,
        ) {
            val had = bytes.remaining
            repeat(count) { bytes.readByte() }
            used(count, had)
        }

        /** Whether [take] took bytes, or did what it is for. */
        private suspend fun step(take: Take): Boolean =
            when (take) {
                Take.Read -> read { use(it, random.nextInt(1, it.remaining + 1)) }
                Take.ReadNone -> read { use(it, 0) }
                Take.ReadAtLeast -> {
                    val atLeast = random.nextInt(1, 20)
                    read(atLeast) { use(it, random.nextInt(0, it.remaining + 1)) }
                }
                Take.Skip ->
                    read {
                        used(it.remaining, it.remaining)
                        it.skip()
                    }
                Take.Copy ->
                    read {
                        used(it.remaining, it.remaining)
                        it.copy()
                    }
                Take.Receive -> receive()
                Take.Owned -> owned()
                Take.Throw -> throwing()
                Take.Deadline -> bounded(ReadPolicy.Bounded(random.nextInt(0, 3).milliseconds)) { use(it, it.remaining) }
                Take.Cancel -> withTimeoutOrNull(random.nextLong(1, 4)) { read { use(it, 1) } } == null
                Take.CancelReceive -> withTimeoutOrNull(random.nextLong(1, 4)) { receive() } == null
            }

        private suspend fun read(
            atLeast: Int = 1,
            block: (Lent) -> Unit,
        ): Boolean = bounded(ReadPolicy.UntilClosed, atLeast, block)

        private suspend fun bounded(
            policy: ReadPolicy,
            atLeast: Int = 1,
            block: (Lent) -> Unit,
        ): Boolean =
            link
                .read(policy, atLeast) {
                    look(it, atLeast)
                    block(it)
                }.fold({ true }, { failed(it, policy) })

        /** No block ran: a deadline passed, or the link ended under bytes that only another verb takes. */
        private fun failed(
            why: Failure,
            policy: ReadPolicy,
        ): Boolean {
            if (why is DeadlinePassed) check(policy != ReadPolicy.UntilClosed) else assertEquals(End.PeerFinished, why)
            return why is DeadlinePassed
        }

        private suspend fun receive(): Boolean {
            val frame = starts.indexOf(at)
            if (frame < 0) return false
            val text = link.receive(TextCodec) { text: String -> text.also { used(frames[frame].length, 0) } }
            assertEquals(frames[frame].drop(2), text.fold({ it }, { error("failed: $it") }))
            return true
        }

        private suspend fun owned(): Boolean {
            val read = rig.owned()
            if (read !is ReadResult.Data) return false
            val size = read.buffer.remaining()
            repeat(size) { assertEquals(wire[at + it].code, read.buffer.readByte().toInt() and 0xFF, "byte ${at + it}") }
            used(size, size)
            return true
        }

        private suspend fun throwing(): Boolean =
            try {
                read {
                    val some = random.nextInt(0, it.remaining + 1)
                    use(it, some)
                    ignored = 0
                    throw RefusedText()
                }
            } catch (_: RefusedText) {
                true
            }
    }

    private companion object {
        const val SEEDS = 500
        const val CHUNK = 30
        const val MOST_STEPS = 20_000
    }
}

@OptIn(InternalSocketApi::class)
internal class ScopedReadsModelOverScriptedChunksTests : ScopedReadsModelTests(::ScriptedRig)

@OptIn(InternalSocketApi::class)
internal class ScopedReadsModelOverMemoryLinkTests : ScopedReadsModelTests(::MemoryRig)
