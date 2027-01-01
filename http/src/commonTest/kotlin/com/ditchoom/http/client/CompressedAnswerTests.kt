@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.client.whole.AnswerRig
import com.ditchoom.http.client.whole.CompressedAnswerSuite
import com.ditchoom.http.client.whole.CountedAnswers
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Server
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Compressed answers over HTTP/1.1. */
class CompressedAnswerH1Test : CompressedAnswerSuite() {
    override fun served(
        memory: CountedAnswers,
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Served.() -> Unit,
    ): TestResult =
        runTest {
            val client = ClientRig(memory = memory, settings = settings)
            Served(this, Http11(this, client), memory).script()
            client.cut().let { }
            runCurrent()
            memory.assertAllBack("HTTP/1.1")
        }

    private class Http11(
        private val test: TestScope,
        private val client: ClientRig,
    ) : AnswerRig {
        override val http: HttpClient get() = client.http
        override val url: String = "$PLAIN/x"
        private var framing = Framing.Chunks

        private enum class Framing { Chunks, Length }

        /** The connection the newest request is on: a new one when the client dialled for it. */
        private fun link(): MachineHarness {
            val net = client.net(PLAIN)
            if (net.waiting > 0) {
                net.open().let { }
                test.runCurrent()
            }
            return net.link
        }

        override fun asked(): List<Pair<String, String>> =
            link().written().substringBefore("\r\n\r\n").split("\r\n").drop(1).map {
                it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
            }

        override fun head(
            status: Int,
            fields: List<Pair<String, String>>,
            length: Int,
            isLast: Boolean,
        ) {
            framing = if (length == AnswerRig.UNSAID) Framing.Chunks else Framing.Length
            val framed =
                when {
                    framing == Framing.Length -> listOf("content-length" to "$length")
                    isLast -> emptyList()
                    else -> listOf("transfer-encoding" to "chunked")
                }
            val link = link()
            link.discardOutput()
            link.feed("HTTP/1.1 $status Said\r\n" + lines(fields + framed) + "\r\n")
        }

        override fun piece(bytes: ByteArray) {
            if (framing == Framing.Length) return feed(bytes)
            feed("${bytes.size.toString(16)}\r\n".encodeToByteArray() + bytes + "\r\n".encodeToByteArray())
        }

        /** What the server sends once the client closed the connection goes nowhere. */
        private fun feed(bytes: ByteArray) {
            val link = link()
            if (!link.isEnded) link.feed(BufferFactory.managed().wrap(bytes))
        }

        override fun end(trailers: List<Pair<String, String>>) {
            if (framing == Framing.Chunks) feed(("0\r\n" + lines(trailers) + "\r\n").encodeToByteArray())
        }

        override fun cut() = link().lose()

        override fun assertCut(end: End) = assertEquals(LossKind.Other, assertIs<End.Lost>(end).why)

        private fun lines(fields: List<Pair<String, String>>) = fields.joinToString("") { "${it.first}: ${it.second}\r\n" }
    }
}

/** Compressed answers over HTTP/2, its flow control paid back by what the caller read. */
class CompressedAnswerH2Test : CompressedAnswerSuite() {
    override fun served(
        memory: CountedAnswers,
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Served.() -> Unit,
    ): TestResult =
        runTest {
            val client = ClientRig(memory = memory, settings = settings)
            Served(this, Http2(this, client), memory).script()
            client.cut().let { }
            runCurrent()
            memory.assertAllBack("HTTP/2")
        }

    private class Http2(
        private val test: TestScope,
        private val client: ClientRig,
    ) : AnswerRig {
        override val http: HttpClient get() = client.http
        override val url: String = "$A/x"

        /** What the client wrote as a server's machine reads it. */
        private val fields = ArrayList<Pair<String, String>>()
        private var stream = 0
        private val reader =
            MachineHarness(
                H2Server(LISTENS, HttpServerOptions.Default, BufferFactory.managed()) { request, on ->
                    fields.clear()
                    for (i in 0 until request.fields.size) {
                        val value = request.fields.value(i)
                        fields += request.fields.name(i).text to value.readText(value.remaining())
                    }
                    stream = on.id
                    Unheard
                },
            )
        private val peer by lazy {
            val link = client.link(A)
            Http2Peer(link).also { it.hello() }
        }

        private fun read(): Http2Peer {
            val to = peer
            test.runCurrent()
            val link = client.net(A).link
            link.flush().let { }
            reader.feed(link.writtenBytes())
            reader.discardOutput()
            return to
        }

        override fun asked(): List<Pair<String, String>> {
            read().let { }
            return fields.toList()
        }

        override fun head(
            status: Int,
            fields: List<Pair<String, String>>,
            length: Int,
            isLast: Boolean,
        ) {
            val said = if (length == AnswerRig.UNSAID) fields else fields + ("content-length" to "$length")
            val to = read()
            to.head(stream, status, *said.toTypedArray(), end = isLast)
        }

        override fun piece(bytes: ByteArray) = peer.data(stream, bytes)

        override fun end(trailers: List<Pair<String, String>>) {
            if (trailers.isEmpty()) peer.data(stream, "", end = true) else peer.trailers(stream, *trailers.toTypedArray())
        }

        override fun cut() = peer.rst(stream, Http2Peer.INTERNAL_ERROR)

        override fun assertCut(end: End) = assertEquals(H2Code.InternalError, assertIs<End.PeerReset>(end).code)
    }

    private companion object {
        /** The reader answers nothing, so its streams stay open. */
        val LISTENS = H2ServerSettings.Default.withMaxConcurrentStreams(1_000)
    }

    private object Unheard : RequestEvents {
        override fun piece(content: ByteSegments) = content.close()

        override fun contentEnded(
            end: End,
            trailers: Fields,
        ) = Unit

        override fun ended(end: End) = Unit
    }
}
