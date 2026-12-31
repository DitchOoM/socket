package com.ditchoom.testsuite.mainthread

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The server and client options and certificates the QUIC-family scenarios share. */
internal object QuicFixtures {
    val alpn = Alpn("main-like")

    val options =
        QuicClientOptions.Default
            .withCertificateCheck(
                QuicCertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    fun tlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(resourcePath("certs/cert.crt")), pathOf(resourcePath("certs/cert.key"))))

    fun resourcePath(name: String): String {
        val url = QuicFixtures::class.java.classLoader.getResource(name) ?: error("missing test resource $name")
        return java.io.File(url.toURI()).absolutePath
    }

    fun text(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate((s.length.coerceAtLeast(1)).bytes).apply {
            writeText(s)
            resetForRead()
        }

    /** Writes [s] on [stream]'s sending direction, freeing the buffer once the write returned. */
    private suspend fun write(
        stream: QuicStream,
        s: String,
    ): StreamWrite {
        val out = text(s)
        return try {
            stream.send.seam.write(out)
        } finally {
            out.freeIfNeeded()
        }
    }

    /** Serves every connection: echo each stream's first chunk back prefixed with `echo:`, then FIN. */
    suspend fun QuicListener<QuicConnection>.serveEcho() =
        serve {
            val connection = this
            connection.acceptEachStream {
                val stream = assertIs<QuicStream>(this)
                val first =
                    stream.receive.seam
                        .read { it.readText(it.remaining()) }
                        .getOrElse { return@acceptEachStream }
                write(stream, "echo:$first")
                stream.send.closeWrite()
            }
        }

    /** Client half: open a stream, write, read the echo, finish — asserting each step resumes on the main-like thread. */
    suspend fun QuicConnection.echoRoundTrip(checkThread: Boolean = true) {
        val stream = open().getOrElse { throw AssertionError("no stream opened: $it") }
        if (checkThread) assertOnMainLike("openStream")
        assertIs<StreamWrite.Written>(write(stream, "hello"))
        if (checkThread) assertOnMainLike("stream write")
        val reply = StringBuilder()
        while (reply.length < "echo:hello".length) {
            val read: ScopedRead<String> = stream.receive.seam.read { it.readText(it.remaining()) }
            reply.append(read.getOrElse { throw AssertionError("the echo ended after '$reply': $it") })
        }
        if (checkThread) assertOnMainLike("stream read")
        assertEquals("echo:hello", reply.toString())
        stream.send.closeWrite()
        if (checkThread) assertOnMainLike("stream finish")
    }
}
