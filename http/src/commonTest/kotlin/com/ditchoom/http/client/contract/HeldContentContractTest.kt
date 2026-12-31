@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.send
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.testkit.HeldContent
import com.ditchoom.http.testkit.HeldContentContract
import com.ditchoom.http.testkit.HeldContentRig
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.ByteOut
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs

/** Content nobody reads is held up to a bound: the rows for HTTP/1.1's client and HTTP/2's client and server, over whole connections. */
abstract class HeldContentRows(
    private val rig: (TestScope) -> HeldContentRig,
) {
    @Test
    fun contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() =
        runTest { HeldContentContract(rig(this)).contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() }

    @Test
    fun contentInSmallWritesIsTakenUpToTheSameBound() =
        runTest { HeldContentContract(rig(this)).contentInSmallWritesIsTakenUpToTheSameBound() }
}

class HeldContentHttp11ClientTest : HeldContentRows({ UnreadAnswer(HttpVersion.Http11, it) })

class HeldContentHttp2ClientTest : HeldContentRows({ UnreadAnswer(HttpVersion.Http2, it) })

class HeldContentHttp2ServerTest : HeldContentRows({ UnreadUpload(it) })

private val BOUND = 256.KiB

/** Writes [content] bytes in writes of [each], telling [wrote] of each once it is over. */
private suspend fun ByteOut.writes(
    content: ByteCount,
    each: ByteCount,
    wrote: (Long) -> Unit = {},
) {
    var left = content.inWholeBytes
    while (left > 0) {
        val now = minOf(left, each.inWholeBytes)
        write { writeText("x".repeat(now.toInt())) }.fold({ }, { throw AssertionError("write: $it") })
        left -= now
        wrote(now)
    }
}

private suspend fun ReceiveStream.count(): Long {
    var read = 0L
    readEach {
        read += remaining
        skip()
    }.let { }
    return read
}

/** The client's side: a block that has the answer's head and does not read. */
private class UnreadAnswer(
    override val version: HttpVersion,
    private val test: TestScope,
) : HeldContentRig {
    override val bound = BOUND
    override val peersQueue = 0.bytes

    override suspend fun offer(
        content: ByteCount,
        each: ByteCount,
    ): HeldContent =
        with(test) {
            val net = FakeNetwork(this)
            val served = ConnectionScope(backgroundScope, net.config())
            net.host("files.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                            serve {
                                if (version == HttpVersion.Http2) {
                                    served.serveHttp2(transport(net.config()), onTheTests(test)) { answers(content, each) }.let { }
                                } else {
                                    answers(content, each)
                                }
                            }
                        }.let { }
                }
            }
            val settings = HttpSettings.Default.withVersions(Versions.Only(version)).withHeldBytes(bound)
            val http = net.httpClient(ConnectionScope(backgroundScope, net.config()), settings.withH2(settings.h2.withStreamWindow(bound)))
            val began = CompletableDeferred<HttpResponse>()
            val reads = CompletableDeferred<Unit>()
            val call =
                async {
                    http.get("http://files.test/big") {
                        began.complete(this)
                        reads.await()
                        body.count()
                    }
                }
            call.invokeOnCompletion { began.completeExceptionally(AssertionError("the block never ran")) }
            val held = began.await()
            // The network has no delay: all that comes for a block that does not read is here when nothing is due now.
            runCurrent()
            val taken = held.download.received
            reads.complete(Unit)
            HeldContent(taken, assertIs<HttpResult.Success<Long>>(call.await()).value.bytes)
        }

    private suspend fun TcpConnection.answers(
        content: ByteCount,
        each: ByteCount,
    ) {
        var isFirst = true
        readEach {
            skip()
            if (!isFirst) return@readEach
            isFirst = false
            this@answers.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: ${content.inWholeBytes}\r\n\r\n") }.let { }
            this@answers.writes(content, each)
        }.let { }
    }

    private suspend fun Http2ServerExchange.answers(
        content: ByteCount,
        each: ByteCount,
    ): Responded = respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) { writes(content, each) }
}

/** HTTP/2's server side: a handler that has the request's head and does not read. */
private class UnreadUpload(
    private val test: TestScope,
) : HeldContentRig {
    override val version = HttpVersion.Http2
    override val bound = BOUND

    /** The client's own queue of what its app wrote. */
    override val peersQueue = 128.KiB

    override suspend fun offer(
        content: ByteCount,
        each: ByteCount,
    ): HeldContent =
        with(test) {
            val net = FakeNetwork(this)
            val served = ConnectionScope(backgroundScope, net.config())
            val began = CompletableDeferred<Unit>()
            val reads = CompletableDeferred<Unit>()
            val got = CompletableDeferred<Long>()
            val options = onTheTests(test)
            val server = options.withSettings(options.settings.withProtocol(H2Settings.Default.withStreamWindow(bound)))
            net.host("files.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                            serve {
                                served
                                    .serveHttp2(transport(net.config()), server) {
                                        began.complete(Unit)
                                        reads.await()
                                        got.complete(request.body.count())
                                        respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty))
                                    }.let { }
                            }
                        }.let { }
                }
            }
            val http =
                net.httpClient(
                    ConnectionScope(backgroundScope, net.config()),
                    HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http2)),
                )
            var written = 0L
            val upload = HttpContent.streamed("text/plain", TransferTotal.Known(content)) { writes(content, each) { written += it } }
            val call = async { http.send(HttpRequest.of(Method.Post, "http://files.test/up").withContent(upload)) { } }
            began.await()
            runCurrent()
            val taken = written
            reads.complete(Unit)
            val read = got.await()
            call.await().let { }
            HeldContent(taken.bytes, read.bytes)
        }
}

private fun onTheTests(test: TestScope): Http2ServerOptions =
    StandardTestDispatcher(test.testScheduler).let { Http2ServerOptions.Default.withDispatcher(it).withWorkers(it) }
