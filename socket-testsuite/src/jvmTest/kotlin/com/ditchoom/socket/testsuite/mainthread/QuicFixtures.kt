package com.ditchoom.socket.testsuite.mainthread

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.getOrElse
import com.ditchoom.socket.quic.Alpn
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.read
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The server and client options and certificates the QUIC-family scenarios share. */
internal object QuicFixtures {
    val alpn = Alpn("main-like")

    val options =
        QuicOptions.Default.withPeerVerification(PeerVerification.Skipped).withIdleTimeout(IdleTimeout.After(10.seconds))

    fun tlsConfig() = QuicTlsConfig(certChainPath = resourcePath("certs/cert.crt"), privKeyPath = resourcePath("certs/cert.key"))

    fun resourcePath(name: String): String {
        val url = QuicFixtures::class.java.classLoader.getResource(name) ?: error("missing test resource $name")
        return java.io.File(url.toURI()).absolutePath
    }

    fun text(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(s.length.coerceAtLeast(1)).apply {
            writeString(s, Charset.UTF8)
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
    suspend fun QuicListener.serveEcho() =
        serve {
            val connection = this
            connection.handleStreams { incoming ->
                val stream = assertIs<QuicStream>(incoming)
                val first =
                    stream.receive.seam
                        .read { it.readString(it.remaining(), Charset.UTF8) }
                        .getOrElse { return@handleStreams }
                write(stream, "echo:$first")
                stream.send.finish()
            }
        }

    /** Client half: open a stream, write, read the echo, finish — asserting each step resumes on the main-like thread. */
    suspend fun QuicConnection.echoRoundTrip(checkThread: Boolean = true) {
        val stream = openStream().getOrElse { throw AssertionError("no stream opened: $it") }
        if (checkThread) assertOnMainLike("openStream")
        assertIs<StreamWrite.Written>(write(stream, "hello"))
        if (checkThread) assertOnMainLike("stream write")
        val reply = StringBuilder()
        while (reply.length < "echo:hello".length) {
            val read: ScopedRead<String> = stream.receive.seam.read { it.readString(it.remaining(), Charset.UTF8) }
            reply.append(read.getOrElse { throw AssertionError("the echo ended after '$reply': $it") })
        }
        if (checkThread) assertOnMainLike("stream read")
        assertEquals("echo:hello", reply.toString())
        stream.send.finish()
        if (checkThread) assertOnMainLike("stream finish")
    }
}
