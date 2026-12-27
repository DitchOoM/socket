package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Linux's engine over a kernel that answers a read of the page cache the way 5.9 and 5.10 do: 0 in the middle of a file that goes on
 * (readv(2), BUGS), fewer bytes than asked, and "not now". Every rule of [FileContract] holds, so a file is read to its last byte and the end
 * is told by a read that waits (the lane or the ring), never by the cache's 0.
 */
class ScriptedKernelContractTests : FileContract() {
    /** One call in five answers 0, one 3 bytes at most, one "not now"; the others what the kernel holds. */
    private class FlakyKernel : KernelCall {
        var zeros = 0
        var shorts = 0
        private var calls = 0

        override fun read(
            fd: Int,
            address: Long,
            room: Int,
            at: Long,
        ): Long =
            when (calls++ % 5) {
                1 -> {
                    zeros++
                    0
                }
                2 -> {
                    shorts++
                    KernelCall.Kernel.read(fd, address, minOf(room, 3), at)
                }
                3 -> -11
                else -> KernelCall.Kernel.read(fd, address, room, at)
            }
    }

    private val kernel = FlakyKernel()

    private fun held(of: ByteArray) =
        BufferFactory.managed().allocate(of.size.bytes).also { buffer ->
            for (byte in of) buffer.writeByte(byte)
            buffer.resetForRead()
        }

    override suspend fun rig(): FileRig =
        FileRig(
            FileSystem(PosixFileEngine(newPosixLane(), readsFor = ReadsFor { cachedFirst(it, kernel) })),
            FilePath.of(newTempDir()).fold({ it }, { error("$it") }),
        )

    /** The contract's reads could have gone around the script: this one cannot, and sees that the kernel's 0 and short answers happened. */
    @Test
    fun aFileIsReadWholeThroughTheKernelsZerosAndShortReads() =
        runTest {
            val rig = rig()
            val path = rig.dir.resolve("whole").fold({ it }, { error("$it") })
            val content = ByteArray(40_000) { (it * 7 + it / 251).toByte() }
            rig.fs.write(path, Create.New) { write(FilePosition.Start, held(content)) }.fold({ }, { error("$it") })
            val read = ByteArray(content.size)
            var total = 0
            rig.fs
                .read(path) {
                    val into = BufferFactory.Default.allocate(1_000.bytes)
                    while (true) {
                        into.resetForWrite()
                        val got = read(FilePosition.Start + total.bytes, into).fold({ it }, { error("$it") })
                        if (got.isEnd) break
                        into.resetForRead()
                        into.readByteArray(got.count).copyInto(read, total)
                        total += got.count
                    }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(content.size, total, "the file was read short")
            assertTrue(content.contentEquals(read))
            val hit = "${kernel.zeros} zeros, ${kernel.shorts} short reads"
            assertTrue(kernel.zeros > 0 && kernel.shorts > 0, "the script was never hit: $hit")
        }
}
