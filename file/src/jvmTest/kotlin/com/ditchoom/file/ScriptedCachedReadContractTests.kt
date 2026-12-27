package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.DirectorySyncSupport
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The engine of a system that has reads of the page cache (Android: [FileCache.Of]), whose kernel answers them the way Linux 5.9 and 5.10 do:
 * 0 in the middle of a file that goes on (readv(2), BUGS), fewer bytes than asked, and "not now". Every rule of [FileContract] holds, so a file
 * is read to its last byte and the end is told by a read that waits, never by the cache's 0.
 */
class ScriptedCachedReadContractTests : FileContract() {
    override val directorySync: DirectorySyncSupport
        get() = if (File.separatorChar == '\\') DirectorySyncSupport.Refused else DirectorySyncSupport.Supported

    /** A kernel that answers one call in five with 0, one with 3 bytes, one with "not now", the rest with what it holds. */
    private class FlakyKernel(
        private val channel: FileChannel,
    ) : Descriptor {
        var zeros = 0
        var shorts = 0
        var calls = 0

        override fun readCached(
            at: Long,
            address: Long,
            count: Int,
        ): Long =
            when (calls++ % 5) {
                1 -> {
                    zeros++
                    0
                }
                2 -> {
                    shorts++
                    from(at, address, minOf(count, 3))
                }
                3 -> -11
                else -> from(at, address, count)
            }

        private fun from(
            at: Long,
            address: Long,
            count: Int,
        ): Long {
            val part = ByteBuffer.allocate(count)
            val got = channel.read(part, at)
            if (got <= 0) return 0
            UNSAFE.copyMemory(part.array(), BYTE_BASE, null, address, got.toLong())
            return got.toLong()
        }

        override fun close() {}
    }

    private val kernels = ArrayList<FlakyKernel>()

    private val opens =
        FileOpens { path, opening, lane ->
            FileOpens.Platform.open(path, opening, lane).fold({
                val kernel = FlakyKernel(it.channel).also { k -> synchronized(kernels) { kernels += k } }
                Outcome.ok(OpenFile(it.channel, FileCache.Of(DescriptorReads(kernel) { close -> close() })))
            }, { Outcome.failed(it) })
        }

    override suspend fun rig(): FileRig {
        val dir = Files.createTempDirectory("scripted-cached-read")
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        return FileRig(FileSystem(JvmFileEngine(newJvmLane(), opens = opens)), FilePath.of(dir.toString()).fold({ it }, { error("$it") }))
    }

    /** The contract's reads could have gone around the script: this one cannot, and sees that the kernel's 0 and short answers happened. */
    @Test
    fun aFileIsReadWholeThroughTheKernelsZerosAndShortReads() =
        runTest {
            val rig = rig()
            val path = rig.dir.resolve("whole").fold({ it }, { error("$it") })
            val content = ByteArray(40_000) { (it * 7 + it / 251).toByte() }
            File(path.text).writeBytes(content)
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
            val seen = synchronized(kernels) { kernels.toList() }
            assertTrue(
                seen.sumOf {
                    it.zeros
                } > 0 &&
                    seen.sumOf { it.shorts } > 0,
                "the script was never hit: zeros and short reads ${seen.map { it.zeros to it.shorts }}",
            )
        }

    private companion object {
        val UNSAFE: sun.misc.Unsafe =
            sun.misc.Unsafe::class.java
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null) as sun.misc.Unsafe
        val BYTE_BASE: Long = UNSAFE.arrayBaseOffset(ByteArray::class.java).toLong()
    }
}
