package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.heapIntoOf
import com.ditchoom.socket.quic.network
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A stream write's copy into the outbox takes part of a caller's buffer and moves its position past it, and never writes
 * its limit: a reader of the buffer on another thread never sees it cut short. The interleaving is forced: the copy stops
 * at the first moment the limit stands changed and the reader reads there; a copy that never changes it lets the reader
 * read after.
 */
class StreamCopyLeavesTheLimitTests {
    @Test
    fun aBufferWithNeitherAddressNorArrayKeepsItsLimitWhileCopied() = race(::Gated)

    @Test
    fun aBufferOverAHeapArrayKeepsItsLimitWhileCopied() = race(::GatedArray)

    private fun race(gate: (PlatformBuffer, Pause) -> Gated) {
        val pause = Pause()
        val source = gate(heap(), pause)
        val chunk = BufferFactory.network().allocate(BYTES.size)
        val failure = AtomicReference<Throwable>()
        val seen = AtomicInteger(-1)
        val copier =
            thread(name = "copier") {
                try {
                    NativeBytes.addressing(
                        chunk,
                        at = { address -> copyIntoRing(source, address, 0, TAKEN, heapIntoOf(chunk, address)) },
                        notAddressable = { error("the network factory made a chunk with no address") },
                    )
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    pause.release()
                }
            }
        val reader =
            thread(name = "reader") {
                try {
                    assertTrue(pause.awaitChanged(), "the copy neither changed the limit nor finished")
                    seen.set(source.limit())
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    pause.readerDone()
                }
            }
        copier.join()
        reader.join()
        failure.get()?.let { throw AssertionError("a thread failed", it) }
        assertEquals(BYTES.size, seen.get(), "the reader saw the limit cut short mid-copy: ${pause.stopped()}")
        assertEquals(0, source.limitWrites.get(), "the caller's limit was never written")
        assertEquals(TAKEN, source.position(), "the position moved past the bytes taken")
        assertEquals(BYTES.take(TAKEN), List(TAKEN) { chunk[it] })
        chunk.freeNativeMemory()
    }

    /** The copier's stop: held once, at the first moment the limit stands changed, until the reader read. */
    class Pause {
        private val held = AtomicBoolean()
        private val changed = CountDownLatch(1)
        private val read = CountDownLatch(1)

        fun atChanged() {
            if (!held.compareAndSet(false, true)) return
            changed.countDown()
            read.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun release() = changed.countDown()

        fun awaitChanged(): Boolean = changed.await(WAIT_SECONDS, TimeUnit.SECONDS)

        fun readerDone() = read.countDown()

        fun stopped(): Boolean = held.get()
    }

    /** A buffer with neither address nor array whose limit writes are counted, paused once the limit stands changed. */
    open class Gated(
        private val inner: PlatformBuffer,
        private val pause: Pause,
    ) : ReadBuffer by inner {
        private val original = inner.limit()
        val limitWrites = AtomicInteger()

        override fun setLimit(limit: Int) {
            limitWrites.incrementAndGet()
            inner.setLimit(limit)
            if (inner.limit() != original) pause.atChanged()
        }
    }

    /** [Gated] over a heap array, which a copy may read directly. */
    class GatedArray(
        inner: PlatformBuffer,
        pause: Pause,
    ) : Gated(inner, pause),
        ManagedMemoryAccess by checkNotNull(inner.managedMemoryAccess)

    private fun heap(): PlatformBuffer =
        BufferFactory.managed().allocate(BYTES.size).apply {
            writeBytes(BYTES.toByteArray())
            resetForRead()
        }

    private companion object {
        val BYTES = listOf<Byte>(10, 11, 12, 13, 14, 15, 16, 17)
        const val TAKEN = 5
        const val WAIT_SECONDS = 10L
    }
}
