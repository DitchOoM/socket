package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.quiche.JcaPeerCertificateBackend
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** The tests that ask what a hand-off left behind can see the files while they are there: the certificate's and the key's. */
class KeyFilesTests {
    @Test
    fun theFilesOfARunningHandOffAreSeen() =
        recordedBlocking {
            val before = KeyFiles.now()
            val during = JcaPeerCertificateBackend.withPemFiles(text("certificate"), text("private key")) { KeyFiles.now() }
            assertEquals(2, (during - before).size, "$during")
            assertEquals(emptySet(), KeyFiles.now() - before)
        }

    private fun text(content: String): ReadBuffer =
        BufferFactory.deterministic().allocate(content.length.bytes).apply {
            writeText(content)
            resetForRead()
        }
}
