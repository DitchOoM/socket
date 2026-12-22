package com.ditchoom.leakkit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the kit calls a loop's own memory: decided by the code that asked for the buffer, not by the loops further down the stack. */
class WhoAskedTest {
    @Test
    fun aConnectionsTakeRunOnALoopsTurnIsTheConnectionsAndFailsALane() {
        val frames =
            listOf(
                "com.ditchoom.buffer.pool.Pool.take(Pool.kt:10)",
                "com.ditchoom.quic.quiche.PathKeyTextKt.encodeToNative(PathKeyText.kt:40)",
                "com.ditchoom.quic.quiche.core.path.ClientPaths.move(PathsClient.kt:134)",
                "com.ditchoom.quic.quiche.core.conn.Turn.runOne(Turn.kt:277)",
                "com.ditchoom.quic.quiche.core.loop.Loop.pass(Loop.kt:90)",
            )
        assertFalse(askedByLoop(frames), "the connection asked; the loop only ran its turn")
    }

    @Test
    fun aLoopsOwnSetUpIsTheLoops() {
        val frames =
            listOf(
                "com.ditchoom.quic.quiche.core.loop.LoopSet.start(LoopSet.kt:50)",
                "com.ditchoom.quic.quiche.core.conn.Connect.open(Connect.kt:12)",
            )
        assertTrue(askedByLoop(frames), "a loop class asked for its own memory")
    }

    @Test
    fun aRunWithNoRecordedFrameIsNotCalledTheLoops() {
        assertFalse(askedByLoop(emptyList()))
    }

    @Test
    fun aLoopsSharedSlabAskedThroughAnAllocationHelperIsTheLoops() {
        val frames =
            listOf(
                "com.ditchoom.quic.quiche.core.udp.FactoryMemoryKt.nativeBytes(FactoryMemory.kt:26)",
                "com.ditchoom.quic.quiche.core.loop.SlabSource.slab(SlabSource.kt:57)",
                "com.ditchoom.quic.quiche.core.edge.ClientParts.<init>(ClientParts.kt:88)",
            )
        assertTrue(askedByLoop(frames), "the loop's slab source asked; the connect that happened to be first only triggered it")
    }
}
