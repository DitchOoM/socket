@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.consume
import com.ditchoom.transport.framed
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A real TLS server's reply and close_notify, cut by a FIN at every byte ([TlsCutProxy]). Only the whole of it reads as a
 * clean end; cut anywhere before, what came whole is read and then every read fails, whichever verb reads.
 * [tlsTruncation] says where the platform's TLS cannot tell the two apart.
 */
class TlsTruncationTests {
    private suspend fun cutAt(
        cutAfter: Int,
        test: suspend (TcpConnection) -> Unit,
    ): TlsCutProxy {
        val server = startAlpnTlsServer(ServerAlpn.Absent, ServerEnds.AfterTheFirstEcho)
        val proxy = TlsCutProxy(server.port, REPLY.length, cutAfter)
        val began = TimeSource.Monotonic.markNow()
        coroutineScope {
            val serving = proxy.start(this)
            try {
                withTimeout(20.seconds) {
                    val client =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", proxy.port()),
                                (TransportConfig.Default.leaked().withConnectTimeout(10.seconds)).withTls(TlsConfig.Insecure),
                            ).orReturn {
                                error(
                                    "no connection: $it after ${began.elapsedNow()}; ${proxy.report()}" +
                                        FailureDetail.recent().asDetail(),
                                )
                            }
                    try {
                        proxy.arm()
                        client.write(bytesOf(REPLY)).fold({ }, { error("not sent: $it") })
                        test(client)
                    } finally {
                        client.close()
                    }
                }
            } finally {
                proxy.close()
                serving.cancel()
                server.close()
            }
        }
        return proxy
    }

    /** The length of the reply's record. */
    private suspend fun record(): Int =
        cutAt(Int.MAX_VALUE) {
            it.read(Deadline.Within(10.seconds)) { skip() }.orReturn { why ->
                error("the reply: $why")
            }
        }.record

    /** How a read ended, as text: the bytes it had, or the end it came to. */
    private suspend fun ended(client: TcpConnection): String =
        client.read(Deadline.Within(10.seconds)) { consume() }.fold(
            { "$it more bytes" },
            { why ->
                when {
                    why === End.PeerFinished -> END
                    why is End.Lost && why.why == LossKind.EndUnconfirmed -> "EndUnconfirmed"
                    else -> why.toString()
                }
            },
        )

    private fun onPlatform(ifTold: String) =
        when (tlsTruncation) {
            TlsTruncation.Reported -> ifTold
            TlsTruncation.LooksLikeAnEnd -> END
        }

    @Test
    fun aReplyCutAtAnyByteIsReadAndThenFailsUnlessItsCloseNotifyCame() =
        runTestNoTimeSkipping(timeout = 300.seconds) {
            if (TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
            if (cannotStartNodeTlsServerHere(TlsTruncationTests::class)) return@runTestNoTimeSkipping
            val uncut =
                cutAt(Int.MAX_VALUE) { client ->
                    client.read(Deadline.Within(10.seconds)) { skip() }.orReturn { why -> error("the reply: $why") }
                    repeat(2) { assertEquals(END, ended(client), "close_notify came") }
                }
            val record = uncut.record
            val whole = uncut.seen
            assertTrue(record in 1..<whole, "the reply's record ($record bytes) and a close_notify: $whole bytes")
            for (cut in 0..whole) {
                val where = "cut at byte $cut of $whole"
                cutAt(cut) { client ->
                    if (cut >= record) {
                        val read = client.read(Deadline.Within(10.seconds)) { readString() }.orReturn { why -> error("$where: $why") }
                        assertEquals(REPLY, read, where)
                    }
                    val end = if (cut == whole) END else onPlatform("EndUnconfirmed")
                    repeat(2) { assertEquals(end, ended(client), where) }
                }
            }
        }

    @Test
    fun theScopedVerbsSayTheSame() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
            if (cannotStartNodeTlsServerHere(TlsTruncationTests::class)) return@runTestNoTimeSkipping
            val record = record()
            for (cut in listOf(record, record + 7, Int.MAX_VALUE)) {
                val expected: Failure =
                    if (cut == Int.MAX_VALUE ||
                        tlsTruncation == TlsTruncation.LooksLikeAnEnd
                    ) {
                        End.PeerFinished
                    } else {
                        LinkFailures.unconfirmed
                    }
                val text = REPLY.drop(2)
                cutAt(cut) { client ->
                    val got = StringBuilder()
                    assertEquals(expected, client.readEach { got.append(readString()) })
                    assertEquals(REPLY, got.toString())
                    assertEquals(expected, client.read { }.fold({ error("read") }, { it }))
                }
                cutAt(cut) { client ->
                    assertEquals(text, client.read(TextCodec) { t: String -> t }.fold({ it }, { error("$it") }))
                    assertEquals(expected, client.read(TextCodec) { t: String -> t }.fold({ error(it) }, { it }))
                    assertEquals(expected, client.readEach(TextCodec) { t: String -> error(t) })
                }
            }
        }

    /** Our close and the peer's cut, in both orders: neither reads as a clean end where the cut can be told. */
    @Test
    fun ourCloseBeforeOrAfterTheCutIsNeverACleanEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
            if (cannotStartNodeTlsServerHere(TlsTruncationTests::class)) return@runTestNoTimeSkipping
            val record = record()
            cutAt(record) { client ->
                client.close()
                assertEquals<Failure>(LinkFailures.weClosed, client.read { }.fold({ error("read") }, { it }))
            }
            cutAt(record) { client ->
                client.read(Deadline.Within(10.seconds)) { skip() }.orReturn { why -> error("the reply: $why") }
                assertEquals(onPlatform("EndUnconfirmed"), ended(client))
                client.close()
                if (tlsTruncation == TlsTruncation.Reported) {
                    assertEquals<Failure>(LinkFailures.weClosed, client.read { }.fold({ error("read") }, { it }))
                }
            }
        }

    private companion object {
        const val END = "End"

        /** One [TextCodec] message. Its size marks its record out among the handshake's. */
        val REPLY = framed("a reply of a size no handshake has..")
    }
}

/** The handshake snapshots a failed connect left (Linux native), for a failure's text; empty elsewhere. */
private fun List<String>.asDetail(): String = if (isEmpty()) "" else "\nhandshake snapshots:\n" + joinToString("\n")
