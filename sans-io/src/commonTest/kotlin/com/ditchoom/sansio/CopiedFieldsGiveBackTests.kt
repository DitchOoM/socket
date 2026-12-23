@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Fields copied one by one into the recording's memory: a copy that stops half way gives back every buffer it took. */
class CopiedFieldsGiveBackTests {
    private val memory = FileTestMemory()

    private class Stopped : RuntimeException("stopped")

    private enum class StopsAt { Nothing, SecondName }

    private class Two(
        private val stops: StopsAt,
    ) : Fields {
        override val size: Int get() = 2

        override fun name(index: Int): FieldName =
            if (index == 1 && stops == StopsAt.SecondName) throw Stopped() else FieldName("name-$index")

        override fun value(index: Int): ReadBuffer =
            BufferFactory.managed().allocate(5.bytes).also {
                it.writeText("value")
                it.resetForRead()
            }
    }

    /** [memory], whose buffer number [at] (from one) takes no bytes. */
    private class RefusesTheWrite(
        private val memory: FileTestMemory,
        private val at: Int,
    ) : BufferFactory by memory {
        private var made = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val buffer = memory.allocate(size, byteOrder)
            return if (++made == at) Refuses(buffer) else buffer
        }
    }

    private class Refuses(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = (inner as CloseableBuffer).isFreed

        override fun write(
            buffer: ReadBuffer,
            offset: Int,
            length: Int,
        ): Unit = throw Stopped()

        override fun freeNativeMemory() = inner.freeNativeMemory()
    }

    @Test
    fun aValueThatCannotBeCopiedGivesBackItsOwnBufferAndTheOnesBefore() {
        assertFailsWith<Stopped> { KeptFields.copyOf(Two(StopsAt.Nothing), RefusesTheWrite(memory, at = 2)) }
        assertEquals(0, memory.live, "buffers nobody gave back")
    }

    @Test
    fun aNameThatCannotBeReadGivesBackEveryValue() {
        assertFailsWith<Stopped> { KeptFields.copyOf(Two(StopsAt.SecondName), memory) }
        assertEquals(0, memory.live, "buffers nobody gave back")
    }

    @Test
    fun whatWasCopiedIsGivenBackOnceWithItsFact() {
        val kept = KeptFields.copyOf(Two(StopsAt.Nothing), memory)
        assertEquals(2, memory.live)
        kept.release()
        kept.release()
        assertEquals(0, memory.live)
    }

    @Test
    fun aFileWhoseTrailersCannotBeReadGivesBackEveryBufferTheReaderTook() {
        val peer = Where.Session("server/1")
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        recorder.add(Nanos(10), UploadEnded(peer, 0, KeptFields.copyOf(Two(StopsAt.Nothing), memory)))
        val file = recorder.recording().encode(memory, "server/1", RealBytesOnCi.Allow)
        recorder.release()
        assertEquals(1, memory.live, "the file")
        for (at in 1..2) {
            assertIs<ReadBack.Unreadable>(RecordingFile.read(file, RefusesTheWrite(memory, at)))
            assertEquals(1, memory.live, "only the file is held after trailer $at could not be copied")
        }
        file.freeNativeMemory()
    }
}
