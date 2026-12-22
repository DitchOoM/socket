package com.ditchoom.http.h3

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.http.Fragment
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Redirects
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.Http3RedirectHop
import com.ditchoom.http.h3.client.Http3Reply
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.scaled
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The redirect follower over a real HTTP/3 connection (quiche on loopback): the adapter's reply discarding and cancelling a redirect's
 * stream, the next request on a fresh stream of the same connection, and a repeatable body sent again. A platform subclasses it as it does
 * [Http3LoopbackTestSuite].
 */
abstract class Http3RedirectLoopbackTestSuite : Http3LoopbackHarness() {
    private suspend fun runAgainst(
        server: Http3LoopbackServer,
        block: suspend (RedirectFollower, String) -> Unit,
    ) {
        withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
            val serverJob = launch { connections { server.serve(this) } }
            try {
                connectHttp3(
                    "localhost",
                    port,
                    quicOptions = clientQuicOptions,
                    connectionOptions = connectionOptions,
                    timeout = 15.seconds.scaled,
                ) {
                    val hop = Http3RedirectHop(this)
                    val follower =
                        RedirectFollower({ Outcome.ok(hop) }, connectionOptions.bufferFactory, connectionOptions.clock, Redirects.Default)
                    block(follower, "http://localhost:$port")
                }
            } finally {
                serverJob.cancel()
            }
        }
    }

    private suspend fun RedirectReply.text(): String {
        val response = (this as Http3Reply).response
        val body: PlatformBuffer =
            response.body
                .retainAll(64.MiB)
                .orReturn { throw AssertionError("body: $it") }
                .use { it.contiguous() } as PlatformBuffer
        val text = body.readText(body.remaining())
        body.freeIfNeeded()
        return text
    }

    private suspend fun RedirectFollower.reply(request: RedirectRequest): RedirectReply =
        send(request, Redirects.Default, Fragment.None).fold(ok = { it }, no = { fail("failed: $it") })

    @Test
    fun aRedirectWithABodyIsFollowedOnAFreshStreamOfTheSameConnection() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        if (request.path == "/old") {
                            Http3LoopbackServer.Response(302, listOf(QpackHeaderField("location", "/new")), body = "moved to /new")
                        } else {
                            Http3LoopbackServer.Response(200, body = "at ${request.path} by ${request.method}")
                        }
                    }
                runAgainst(server) { follower, base ->
                    val reply =
                        follower.reply(
                            RedirectRequest(
                                Method.Get,
                                Url("$base/old"),
                                com.ditchoom.http.FieldList(connectionOptions.bufferFactory),
                                RedirectContent.None,
                            ),
                        )
                    try {
                        assertEquals(200, reply.head.status.code)
                        assertEquals(1, assertIs<RedirectChain.Followed>(reply.chain).hops.size)
                        assertEquals("at /new by GET", reply.text())
                    } finally {
                        reply.close()
                    }
                }
            }
        }

    @Test
    fun aPostIs307RedirectedWithItsBodySentAgain() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        if (request.path == "/old") {
                            Http3LoopbackServer.Response(307, listOf(QpackHeaderField("location", "/new")))
                        } else {
                            Http3LoopbackServer.Response(201, body = "${request.method} ${request.path} ${request.body}")
                        }
                    }
                runAgainst(server) { follower, base ->
                    val content = textBuffer("payload")
                    val reply =
                        follower.reply(
                            RedirectRequest(
                                Method.Post,
                                Url("$base/old"),
                                com.ditchoom.http.FieldList(connectionOptions.bufferFactory),
                                RedirectContent.Again(content),
                            ),
                        )
                    try {
                        assertEquals(201, reply.head.status.code)
                        assertEquals("POST /new payload", reply.text())
                        assertTrue(
                            assertIs<RedirectChain.Followed>(reply.chain)
                                .hops
                                .single()
                                .status.code == 307,
                        )
                    } finally {
                        reply.close()
                    }
                }
            }
        }

    @Test
    fun aRedirectBodyOverTheBoundIsCancelledAndTheNextRequestStillAnswers() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        if (request.path == "/old") {
                            Http3LoopbackServer.Response(301, listOf(QpackHeaderField("location", "/new")), body = "x".repeat(64 * 1024))
                        } else {
                            Http3LoopbackServer.Response(200, body = "arrived")
                        }
                    }
                runAgainst(server) { follower, base ->
                    val reply =
                        follower.reply(
                            RedirectRequest(
                                Method.Get,
                                Url("$base/old"),
                                com.ditchoom.http.FieldList(connectionOptions.bufferFactory),
                                RedirectContent.None,
                            ),
                        )
                    try {
                        assertEquals("arrived", reply.text())
                    } finally {
                        reply.close()
                    }
                }
            }
        }
}
