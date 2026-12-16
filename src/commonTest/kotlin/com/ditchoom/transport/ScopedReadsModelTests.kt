@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.outcome.End
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The [ByteVerbsModel] over links that hand their chunks over, as TCP and the testkit's fake socket do, and one that keeps
 * them, as a QUIC stream does.
 */
@OptIn(InternalSocketApi::class)
class ScopedReadsModelTests {
    @AfterTest
    fun theIdleRunsOfTheSharedPoolGoBack() = releaseIdlePoolRuns()

    @Test
    fun everyByteIsSeenOnceAndInOrder() = model(Take.entries) { HandedOver(ScriptedRig()) }

    @Test
    fun everyByteOfAMemoryLinkIsSeenOnceAndInOrder() = model(Take.entries) { HandedOver(MemoryRig()) }

    @Test
    fun everyByteKeptInTheLinksOwnBufferIsSeenOnceAndInOrder() = model(KeptHere.TAKES) { KeptHere() }

    private fun model(
        takes: List<Take>,
        link: () -> ModelLink,
    ) = runTest {
        val taken = mutableMapOf<Take, Int>()
        for (seed in 0 until SEEDS) {
            val made = link()
            try {
                ByteVerbsModel(Random(seed), made).check(taken)
            } catch (failed: Throwable) {
                throw AssertionError("seed $seed: $failed", failed)
            } finally {
                made.close()
            }
        }
        assertEquals(takes.toSet(), taken.keys, "every way was taken: $taken")
    }

    private class HandedOver(
        private val rig: LinkRig,
    ) : ModelLink {
        override val input = rig.link
        override val takes get() = Take.entries

        override suspend fun send(text: String) = rig.send(text)

        override suspend fun end() = rig.end(End.PeerFinished)

        override fun close() = rig.close()

        override suspend fun owned(): ReadBuffer =
            when (val read = rig.owned().bufferOrNull()) {
                is ReadBuffer -> read
                else -> ReadBuffer.EMPTY_BUFFER
            }
    }

    private class KeptHere : ModelLink {
        private val link = ScriptedInPlace()
        override val input =
            object : ByteIn {
                override val readPolicy = Deadline.UntilClosed
                override val scopedReads = link
            }
        override val takes get() = TAKES

        override suspend fun send(text: String) = link.arrive(text)

        override suspend fun end() = link.finish()

        override fun close() = link.close()

        override suspend fun owned(): ReadBuffer = throw UnsupportedOperationException()

        companion object {
            val TAKES = Take.entries - Take.Owned
        }
    }

    private companion object {
        const val SEEDS = 500
    }
}
