@file:OptIn(ExperimentalCoroutinesApi::class, InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.whole.CompressedAnswerSuite
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How much a hostile server has a client unpack ahead of blocks that do not read, over all calls of one HTTP/2 connection. */
class PackedAheadTest {
    /** Counts the bytes a client has of its memory, on the test's one thread. */
    private class Weighed(
        private val inner: BufferFactory = BufferFactory.managed(),
    ) : BufferFactory by inner {
        var out = 0L
        var most = 0L

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out += size.inWholeBytes
            most = maxOf(most, out)
            return Weighing(inner.allocate(size, byteOrder), size.inWholeBytes)
        }

        private inner class Weighing(
            private val buffer: PlatformBuffer,
            private var weight: Long,
        ) : PlatformBuffer by buffer,
            BufferWrapper {
            override fun wrapped(): PlatformBuffer = buffer

            override fun freeNativeMemory() {
                out -= weight
                weight = 0
                buffer.freeNativeMemory()
            }
        }
    }

    /**
     * [calls] blocks that read [first] bytes of [content], [size] bytes unpacked, and then wait: at most [bound] is held for them, and once
     * they go on they all read to the end.
     */
    private fun held(
        calls: Int,
        content: ByteArray,
        size: Long,
        bound: Long,
        first: Int = 1,
        settings: (HttpSettings) -> HttpSettings = { it },
    ): TestResult =
        runTest {
            val memory = Weighed()
            val rig = ClientRig(memory = memory, settings = settings)
            val gate = CompletableDeferred<Unit>()
            val got = LongArray(calls)
            val under =
                List(calls) { n ->
                    async {
                        rig.http.send(HttpRequest.of(Method.Get, "$A/x")) {
                            body
                                .readEach {
                                    got[n] += remaining.toLong()
                                    skip()
                                    if (got[n] >= first) gate.await()
                                }.let { }
                        }
                    }
                }
            runCurrent()
            val peer = rig.peer(A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1000L)
            runCurrent()
            for (n in 0 until calls) peer.head(2 * n + 1, 200, "content-encoding" to "gzip")
            runCurrent()
            val before = memory.out
            memory.most = before
            for (n in 0 until calls) {
                peer.data(2 * n + 1, content)
                runCurrent()
            }
            val most = memory.most - before
            assertTrue(got.all { it >= first }, "a block that asked waits for another")
            assertTrue(most <= bound, "$most bytes held for $calls blocks, more than $bound")
            gate.complete(Unit)
            runCurrent()
            for (n in 0 until calls) peer.data(2 * n + 1, "", end = true)
            runCurrent()
            for (call in under) call.await().success()
            assertEquals(List(calls) { size }, got.toList())
            assertEquals(
                EIGHT_MIB,
                rig.http.core.inflaters.room
                    .left(),
                "all of the room is back",
            )
            rig.cut().let { }
        }

    @Test
    fun ninetySmallAnswersThatUnpackToHugeOnesStayWithinTheBound(): TestResult {
        val bomb = CompressedAnswerSuite.zeros(BOMB)
        assertTrue(bomb.size in 1_000..1_500, "${bomb.size} bytes")
        return held(NINETY, bomb, BOMB.toLong(), EIGHT_MIB + NINETY * EACH)
    }

    /** What came before says nothing of what comes: every block has read a part that hardly shrank, and waits in the huge one. */
    @Test
    fun aContentThatHardlyShrinksFirstAndIsHugeThenStaysWithinTheBound(): TestResult {
        val plain = Random(7).nextBytes(8 * 1024)
        val content = CompressedAnswerSuite.gzip(plain, 1) + CompressedAnswerSuite.zeros(BOMB)
        return held(NINETY, content, BOMB.toLong() + plain.size, EIGHT_MIB + NINETY * EACH, first = plain.size + 1)
    }

    @Test
    fun aBlockThatLeavesOrIsCancelledInTheMiddleGivesItsRoomBack() =
        runTest {
            val rig = ClientRig()
            val room = rig.http.core.inflaters.room
            val calls =
                listOf(true, false).map { waits ->
                    async {
                        rig.http.send(HttpRequest.of(Method.Get, "$A/x")) {
                            body.read { if (waits) awaitCancellation() else skip() }.let { }
                        }
                    }
                }
            runCurrent()
            val peer = rig.peer(A)
            runCurrent()
            for (n in 0..1) peer.head(2 * n + 1, 200, "content-encoding" to "gzip")
            for (n in 0..1) peer.data(2 * n + 1, CompressedAnswerSuite.zeros(BOMB))
            runCurrent()
            assertTrue(room.left() < EIGHT_MIB, "the one that waits has its step")
            calls[1].await().success()
            calls[0].cancel()
            runCurrent()
            assertEquals(EIGHT_MIB, room.left())
            rig.cut().let { }
        }

    @Test
    fun oneCallHoldsNoMoreThanTheClientsHeldBytes(): TestResult =
        held(1, CompressedAnswerSuite.zeros(BOMB), BOMB.toLong(), HELD + EACH) { it.withHeldBytes(HELD.bytes) }

    private companion object {
        const val NINETY = 90
        const val BOMB = 1_179_648
        const val EIGHT_MIB = 8L * 1024 * 1024
        const val HELD = 128L * 1024

        /** 32 KiB that each may always have, and what is there beside it: the wire's piece, the chunk that is read. */
        const val EACH = 48L * 1024
    }
}
