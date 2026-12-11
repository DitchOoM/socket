package com.ditchoom.quic.quiche

import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.testkit.flight.recordedBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A PEM file is the lane's to remove from the moment it exists: a write that fails with anything at all, not only an
 * I/O error, leaves no file behind.
 */
class PemFilesFailureTests {
    @Test
    fun aWriteThatThrowsANonIoExceptionLeavesNoFile() =
        recordedBlocking {
            val before = pemFilesInTemp()
            assertFailsWith<UnreadableContent> {
                JcaPeerCertificateBackend.withPemFiles(text("certificate"), Unreadable(text("private key"))) { Unit }
            }
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
        }

    private fun text(content: String): ReadBuffer =
        BufferFactory.deterministic().allocate(content.length.bytes).apply {
            writeString(content)
            resetForRead()
        }

    private fun pemFilesInTemp(): Set<String> =
        File(System.getProperty("java.io.tmpdir"))
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { it.startsWith("ditchoom-peer-") }
            .toSet()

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
