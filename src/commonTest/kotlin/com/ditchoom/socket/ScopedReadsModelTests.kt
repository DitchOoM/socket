package com.ditchoom.socket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** The [ByteVerbsModel] over a link that hands its chunks over, as TCP does, and one that keeps them, as a QUIC stream does. */
@OptIn(InternalSocketApi::class)
class ScopedReadsModelTests {
    @Test
    fun everyByteIsSeenOnceAndInOrder() = model(Take.entries) { HandedOver() }

    @Test
    fun everyByteKeptInTheLinksOwnBufferIsSeenOnceAndInOrder() = model(KeptHere.TAKES) { KeptHere() }

    private fun model(
        takes: List<Take>,
        link: () -> ModelLink,
    ) = runTest {
        val taken = mutableMapOf<Take, Int>()
        for (seed in 0 until SEEDS) {
            try {
                ByteVerbsModel(Random(seed), link()).check(taken)
            } catch (failed: Throwable) {
                throw AssertionError("seed $seed: $failed", failed)
            }
        }
        assertEquals(takes.toSet(), taken.keys, "every way was taken: $taken")
    }

    private class HandedOver : ModelLink {
        private val chunks = ScriptedChunks()
        override val input = ScriptedIn(chunks)
        override val takes get() = Take.entries

        override suspend fun send(text: String) = chunks.send(text)

        override suspend fun end() = chunks.end(ReadResult.End)

        override suspend fun owned(): ReadBuffer =
            when (val read = input.scopedReads.owned { chunks.next(kotlin.time.Duration.INFINITE) }) {
                is ReadResult.Data -> read.buffer
                else -> ReadBuffer.EMPTY_BUFFER
            }
    }

    private class KeptHere : ModelLink {
        private val link = ScriptedInPlace()
        override val input =
            object : ByteIn {
                override val readPolicy = ReadPolicy.UntilClosed
                override val scopedReads = link
            }
        override val takes get() = TAKES

        override suspend fun send(text: String) = link.arrive(text)

        override suspend fun end() = link.finish()

        override suspend fun owned(): ReadBuffer = throw UnsupportedOperationException()

        companion object {
            val TAKES = Take.entries - Take.Owned
        }
    }

    private companion object {
        const val SEEDS = 500
    }
}
