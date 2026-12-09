package com.ditchoom.socket

import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A real TLS server's reply and close_notify, cut by a FIN at every byte ([TlsCutProxy]). Only the whole of it reads as a
 * clean end; cut anywhere before, what came whole is read and then every read fails, whichever verb reads.
 * [tlsTruncation] says where the platform's TLS cannot tell the two apart.
 */
class TlsTruncationTests {
    private suspend fun cutAt(
        cutAfter: Int,
        test: suspend (ClientSocket) -> Unit,
    ): TlsCutProxy {
        val server = startAlpnTlsServer(ServerAlpn.Absent, ServerEnds.AfterTheFirstEcho)
        val proxy = TlsCutProxy(server.port, REPLY.length, cutAfter)
        coroutineScope {
            val serving = proxy.start(this)
            try {
                withTimeout(20.seconds) {
                    val client =
                        ClientSocket
                            .connect(
                                "127.0.0.1",
                                proxy.port(),
                                (TransportConfig.Default.withConnectTimeout(10.seconds)).withTls(TlsConfig.Insecure),
                            ).orReturn {
                                error("no connection: $it")
                            }
                    try {
                        proxy.arm()
                        client.send(bytesOf(REPLY)).fold({ }, { error("not sent: $it") })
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
    private suspend fun record(): Int = cutAt(Int.MAX_VALUE) { assertIs<ReadResult.Data>(it.read(10.seconds)) }.record

    /** How the deprecated read ended, as text: an end, or the type of what it threw. */
    private suspend fun ended(client: ClientSocket): String =
        try {
            when (val read = client.read(10.seconds)) {
                is ReadResult.Data -> "${read.buffer.remaining()} more bytes"
                else -> read.toString()
            }
        } catch (e: SocketClosedException.EndUnconfirmed) {
            "EndUnconfirmed"
        }

    private fun onPlatform(ifTold: String) =
        when (tlsTruncation) {
            TlsTruncation.Reported -> ifTold
            TlsTruncation.LooksLikeAnEnd -> ReadResult.End.toString()
        }

    @Test
    fun aReplyCutAtAnyByteIsReadAndThenFailsUnlessItsCloseNotifyCame() =
        runTestNoTimeSkipping(timeout = 300.seconds) {
            if (isRunningInSimulator() || TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
            val uncut =
                cutAt(Int.MAX_VALUE) { client ->
                    assertIs<ReadResult.Data>(client.read(10.seconds))
                    repeat(2) { assertEquals(ReadResult.End.toString(), ended(client), "close_notify came") }
                }
            val record = uncut.record
            val whole = uncut.seen
            assertTrue(record in 1..<whole, "the reply's record ($record bytes) and a close_notify: $whole bytes")
            for (cut in 0..whole) {
                val where = "cut at byte $cut of $whole"
                cutAt(cut) { client ->
                    if (cut >= record) {
                        val read = assertIs<ReadResult.Data>(client.read(10.seconds), where)
                        assertEquals(REPLY, read.buffer.readString(read.buffer.remaining()), where)
                    }
                    val end = if (cut == whole) ReadResult.End.toString() else onPlatform("EndUnconfirmed")
                    repeat(2) { assertEquals(end, ended(client), where) }
                }
            }
        }

    @Test
    fun theScopedVerbsSayTheSame() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (isRunningInSimulator() || TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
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
                    assertEquals(expected, client.readEach { got.append(it.readString()) })
                    assertEquals(REPLY, got.toString())
                    assertEquals(expected, client.read { }.fold({ error("read") }, { it }))
                }
                cutAt(cut) { client ->
                    assertEquals(text, client.receive(TextCodec) { t: String -> t }.fold({ it }, { error("$it") }))
                    assertEquals(expected, client.receive(TextCodec) { t: String -> t }.fold({ error(it) }, { it }))
                    assertEquals(expected, client.receiveEach(TextCodec) { t: String -> error(t) })
                }
            }
        }

    /** Our close and the peer's cut, in both orders: neither reads as a clean end where the cut can be told. */
    @Test
    fun ourCloseBeforeOrAfterTheCutIsNeverACleanEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (isRunningInSimulator() || TransportKind.TCP !in networkCapabilities().transports) return@runTestNoTimeSkipping
            val record = record()
            cutAt(record) { client ->
                client.close()
                assertEquals<Failure>(LinkFailures.weClosed, client.read { }.fold({ error("read") }, { it }))
            }
            cutAt(record) { client ->
                assertIs<ReadResult.Data>(client.read(10.seconds))
                assertEquals(onPlatform("EndUnconfirmed"), ended(client))
                client.close()
                val after = runCatching { client.read(10.seconds) }
                if (tlsTruncation == TlsTruncation.Reported) assertIs<SocketClosedException>(after.exceptionOrNull(), "$after")
            }
        }

    private companion object {
        /** One [TextCodec] message. Its size marks its record out among the handshake's. */
        val REPLY = framed("a reply of a size no handshake has..")
    }
}
