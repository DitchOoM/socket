@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A PEM file is the lane's to remove from the moment `mkstemp` made it: a write that fails with anything at all leaves no
 * file behind, and content without native memory is written, not failed.
 */
class PemFilesFailureNativeTests {
    @Test
    fun aWriteThatThrowsANonIoExceptionLeavesNoFile() =
        recordedBlocking {
            val before = pemFilesInTemp()
            assertFailsWith<UnreadableContent> {
                withPosixPemFiles(text("certificate"), Unreadable(text("private key"))) { Unit }
            }
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
        }

    @Test
    fun contentWithoutNativeMemoryIsWritten() =
        recordedBlocking {
            val before = pemFilesInTemp()
            val written = withPosixPemFiles(text("certificate"), text("private key")) { tls -> NativeTestFiles.readText(tls.privKeyPath) }
            assertEquals("private key", written, "the key's file holds its content")
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
        }

    /** Managed memory: a heap buffer with no native address. */
    private fun text(content: String): ReadBuffer =
        BufferFactory.managed().allocate(content.length.bytes).apply {
            writeString(content)
            resetForRead()
        }

    private fun pemFilesInTemp(): Set<String> {
        val dir = getenv("TMPDIR")?.toKString()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: "/tmp"
        return NativeTestFiles.namesIn(dir).filter { it.startsWith("ditchoom-peer-") }.toSet()
    }

    private class UnreadableContent : IllegalStateException("content unreadable")

    /** Content whose bytes cannot be read: every read of where they are throws, as a freed buffer's does. */
    private class Unreadable(
        real: ReadBuffer,
    ) : ReadBuffer by real {
        override fun position(): Int = throw UnreadableContent()

        override fun limit(): Int = throw UnreadableContent()

        override fun remaining(): Int = throw UnreadableContent()
    }
}
