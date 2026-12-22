@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals

/** A factory whose buffers count their frees: the request fields a followed call builds come from the injected one and go back to it once. */
private class Counting(
    private val inner: BufferFactory = BufferFactory.Default,
) : BufferFactory {
    val made = ArrayList<Frees>()

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Frees(inner.allocate(size, byteOrder)).also { made.add(it) }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    class Frees(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        val frees = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            frees.incrementAndFetch()
            inner.freeNativeMemory()
        }
    }
}

class RedirectMemoryTest {
    private fun chain(rig: Rig) {
        rig.on("http://a.test/a", redirect(307, "http://b.test/b"))
        rig.on("http://b.test/b", redirect(307, "/c"))
        rig.on("http://b.test/c", ok())
    }

    @Test
    fun theFieldsOfEveryHopAreGivenBackExactlyOnceWhenTheCallerClosesTheReply() =
        runTest {
            val rig = Rig()
            chain(rig)
            val buffers = Counting()
            val reply =
                RedirectFollower(rig.hops, buffers, RecordingClock()).send(post("http://a.test/a", repeatable(), "X" to "1")).fold(ok = {
                    it
                }, no = { error("$it") })
            assertEquals(2, buffers.made.size)
            // The first hop's fields went back when the second was built; the last one's go with the reply.
            assertEquals(listOf(1, 0), buffers.made.map { it.frees.load() })
            reply.close()
            reply.close()
            assertEquals(listOf(1, 1), buffers.made.map { it.frees.load() })
        }

    @Test
    fun theFieldsAreGivenBackOnAFailureAndOnACancel() =
        runTest {
            val failing = Rig()
            chain(failing)
            failing.refuseDial(Origin("http://b.test"))
            val buffers = Counting()
            RedirectFollower(
                failing.hops,
                buffers,
                RecordingClock(),
            ).send(get("http://a.test/a")).fold(ok = { error("answered") }, no = { })
            assertEquals(emptyList(), buffers.made.filter { it.frees.load() != 1 })

            val hanging = Rig()
            hanging.on("http://a.test/a", redirect(307, "/b"))
            hanging.on("http://a.test/b", Script.Hang)
            val held = Counting()
            val job = launch { RedirectFollower(hanging.hops, held, RecordingClock()).send(get("http://a.test/a")) }
            runCurrent()
            job.cancel()
            runCurrent()
            assertEquals(1, held.made.size)
            assertEquals(listOf(1), held.made.map { it.frees.load() })
            hanging.assertAllClosedOnce()
        }
}
