@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicStream
import com.ditchoom.transport.ByteVerbsModel
import com.ditchoom.transport.ModelLink
import com.ditchoom.transport.Take
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.send
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** TCP's random model of the byte verbs, on QUIC streams: a stream for each seed, several at a time. */
class StreamVerbsModelTests {
    @Test
    fun everyByteIsSeenOnceAndInOrder() =
        bothEnds(limit = 4.minutes) { ends ->
            val taken = mutableMapOf<Take, Int>()
            (0 until SEEDS)
                .chunked(SEEDS / LANES)
                .map { seeds ->
                    async {
                        for (seed in seeds) {
                            val (near, far) = ends.stream()
                            try {
                                ByteVerbsModel(Random(seed), Streams(near, far)).check(taken)
                                near.send.finish()
                            } catch (failed: Throwable) {
                                throw AssertionError("seed $seed: $failed", failed)
                            }
                        }
                    }
                }.awaitAll()
            assertEquals(Streams.TAKES.toSet(), taken.keys, "every way was taken: $taken")
        }

    /**
     * Lanes open streams concurrently, so the server can see a later-opened stream first: the kit pairs a client
     * stream with the server end of the same id, never with whichever arrived next (the API 29 emulator run where
     * three lanes read each other's bytes).
     */
    @Test
    fun aStreamIsPairedWithTheServerEndOfItsOwnId() =
        bothEnds { ends ->
            val first = ends.opened()
            val second = ends.opened()
            // Asked for in the other order than they were opened, as two lanes can: each gets its own id's end.
            assertEquals(second.id, ends.farEndOf(second).id, "the server end of the second stream")
            assertEquals(first.id, ends.farEndOf(first).id, "the server end of the first stream")
        }

    private class Streams(
        near: QuicStream,
        private val far: QuicStream,
    ) : ModelLink {
        override val input = near.receive
        override val takes get() = TAKES

        override suspend fun send(text: String) = far.send.send(bytesOf(text)).fold({ }, { throw AssertionError("not sent: $it") })

        override suspend fun end() = far.send.finish().fold({ }, { throw AssertionError("not finished: $it") })

        override suspend fun owned(): ReadBuffer = throw UnsupportedOperationException()

        companion object {
            val TAKES = Take.entries - Take.Owned
        }
    }

    private companion object {
        const val SEEDS = 500
        const val LANES = 10
    }
}
