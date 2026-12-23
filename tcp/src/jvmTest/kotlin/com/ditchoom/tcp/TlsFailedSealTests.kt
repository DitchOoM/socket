@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeBytes
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A seal that fails ends the connection for good in both directions: the JDK's engine calls its inbound done when it fails, and the
 * next read answers the failure, never the clean end an engine's inbound-done would be.
 */
class TlsFailedSealTests {
    /** An engine whose wrap fails as the JDK's does: with the inbound closed. */
    private class FailsToSeal(
        engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        var failing = false

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): javax.net.ssl.SSLEngineResult {
            if (!failing) return super.wrap(srcs, offset, length, dst)
            try {
                closeInbound()
            } catch (_: SSLException) {
                // The JDK's engine says it closed its inbound with no close_notify, and is done with it.
            }
            throw SSLException("the engine cannot seal")
        }
    }

    @Test
    fun aReadAfterASealThatFailedAnswersTheFailureNotACleanEnd() {
        lateinit var engine: FailsToSeal
        val pair = InMemoryTlsPair(engineFor = { FailsToSeal(it).also { made -> engine = made } })
        runBlocking {
            withTimeout(20.seconds) {
                pair.handshake()
                engine.failing = true
                val written = runCatching { pair.client.wrap(plain("x"), Duration.INFINITE) }.exceptionOrNull()
                assertIs<TlsFault>(assertIs<TransportException>(written).failure)
                val read = runCatching { pair.client.unwrap(Duration.INFINITE) }
                assertEquals(
                    written.failure,
                    assertIs<TransportException>(read.exceptionOrNull(), "the read answered ${read.getOrNull()}").failure,
                )
            }
        }
    }

    private fun plain(text: String): BaseJvmBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }
}
