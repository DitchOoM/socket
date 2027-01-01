@file:OptIn(InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.ByteOut
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A request's and an answer's content arrive byte for byte when the peer reads nothing until the stream's window and its send queue are full,
 * however the content is written: a buffer, a `write { }`, or segments. Every one of them lies in memory larger than it, whose rest is [BEHIND];
 * no such byte arrives. On virtual time, so the order is forced.
 */
class Http3BodyPastAFullQueueVirtualTest {
    @Test
    fun theContentOfBothDirectionsArrivesAsWritten() =
        VirtualPair.with(OPTIONS, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val serverReads = CompletableDeferred<Unit>()
            val clientReads = CompletableDeferred<Unit>()
            var requestWritten = false
            var answerBegun = false
            var answerWritten = false
            var requestGot: Arrived? = null
            var answerGot: Arrived? = null
            val serving =
                launch {
                    server.serveHttp3(pair.serving()) {
                        serverReads.await()
                        requestGot =
                            request.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("request: $it") }
                                .use { all -> all.contiguous().arrived() }
                        respond(h3Head(Status(200), Fields.Empty)) {
                            answerBegun = true
                            writeEveryWay()
                            answerWritten = true
                        }
                    }
                }
            val requesting =
                launch {
                    client.overHttp3 {
                        val response =
                            request(
                                Method.Post,
                                Authority("localhost"),
                                RequestTarget("/up"),
                                headers = Fields.Empty,
                                body = {
                                    var at = 0
                                    for (size in SIZES + SIZES + SIZES) {
                                        val bytes = part(at, size)
                                        write(bytes).getOrElse { error("not written: $it") }
                                        bytes.freeIfNeeded()
                                        at += size
                                    }
                                    requestWritten = true
                                },
                            )
                        try {
                            clientReads.await()
                            answerGot =
                                response.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("answer: $it") }
                                    .use { all -> all.contiguous().arrived() }
                        } finally {
                            response.close()
                        }
                    }
                }
            try {
                pair.runFor(300.milliseconds)
                assertFalse(requestWritten, "the request's writer waits: the window and the queue are full")
                serverReads.complete(Unit)
                pair.runUntil(within = 30.seconds) { answerBegun }
                pair.runFor(300.milliseconds)
                assertFalse(answerWritten, "the answer's writer waits: the window and the queue are full")
                clientReads.complete(Unit)
                pair.runUntil(within = 30.seconds) { answerGot != null }
                assertEquals(Arrived(TOTAL, NONE), requestGot, "the request's content")
                assertEquals(Arrived(TOTAL, NONE), answerGot, "the answer's content")
            } finally {
                requesting.cancel()
                serving.cancel()
                pair.runUntil(within = 30.seconds) { requesting.isCompleted && serving.isCompleted }
            }
        }

    /** How many bytes came, and the first that is not the one written there. */
    private data class Arrived(
        val count: Int,
        val firstWrong: Int,
    )

    private fun ReadBuffer.arrived(): Arrived {
        val count = remaining()
        val wrong = (0 until count).firstOrNull { readByte() != byteAt(it) } ?: NONE
        freeIfNeeded()
        return Arrived(count, wrong)
    }

    private suspend fun ByteOut.writeEveryWay() {
        var at = 0
        for (size in SIZES) {
            write { repeat(size) { writeByte(byteAt(at++)) } }.getOrElse { error("not written: $it") }
        }
        for (size in SIZES) {
            val chain = ChainedWriteBuffer()
            repeat(size) { chain.writeByte(byteAt(at++)) }
            write(byteSegmentsOf(chain.sealHandle())).getOrElse { error("not written: $it") }
        }
        for (size in SIZES) {
            val bytes = part(at, size)
            write(bytes).getOrElse { error("not written: $it") }
            bytes.freeIfNeeded()
            at += size
        }
    }

    /** [size] bytes of the content from [at] on, in the middle of memory that is otherwise [BEHIND]. */
    private fun part(
        at: Int,
        size: Int,
    ): PlatformBuffer =
        BufferFactory.deterministic().allocate((size + 2 * MARGIN).bytes).also { memory ->
            memory.fill(BEHIND)
            memory.position(MARGIN)
            repeat(size) { memory.writeByte(byteAt(at + it)) }
            memory.position(MARGIN)
            memory.setLimit(MARGIN + size)
        }

    private companion object {
        const val NONE = -1
        const val WINDOW = 65_536
        const val MARGIN = 1_000
        const val BEHIND: Byte = 0

        /** A run the queue keeps without a copy, some larger and smaller ones, and one of several runs. */
        val SIZES = listOf(16_384, 20_000, 16_384, 1_000, 40_000, 105_536)
        val TOTAL = 3 * SIZES.sum()

        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(Http3Alpn))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withIncomingStreams(IncomingStreams.Accept())
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxStreamDataBidiLocal(WINDOW.bytes)
                        .withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
                )

        /** Never [BEHIND], and no period a frame or a chunk could share. */
        fun byteAt(index: Int): Byte = (1 + index % 251).toByte()
    }
}
