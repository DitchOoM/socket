@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.testkit.contract.TlsHalfClose
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Rules of TLS towards a peer, on every platform and without a TLS library of the test's own: the peer is ours, or a relay that reads records. */
class TlsPeerRulesTests {
    private val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)

    /**
     * RFC 8446 section 6.1: our close_notify ends our direction, and we wait for nothing of the peer's. A peer that had said its own and
     * closed answers ours with a reset; whether that is here before `closeWrite` returns is chance, and no part of its answer.
     */
    @Test
    fun aCloseWriteToAPeerThatSaidGoodbyeAndClosedIsDone() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!cannotStartNodeTlsServerHere(TlsPeerRulesTests::class)) {
                val closed = CompletableDeferred<Unit>()
                // IPv6 loopback where there is one: a machine in the way of 127.0.0.1 (WSL's mirrored network) delays the reset.
                val host = if (supportsIPv6()) "::1" else "127.0.0.1"
                withTlsServer(
                    TlsPeerRulesTests::class,
                    at = IpAddress(host),
                    // A short goodbye: the server's socket is gone, and does not linger for what the client still sends.
                    config = config.withWritePolicy(Deadline.Within(50.milliseconds)),
                    handler = {
                        closeInBackground()
                        closed.complete(Unit)
                    },
                ) { port ->
                    val client =
                        TcpConnection
                            .connect(
                                Dial(host, port),
                                TlsConfig.Insecure,
                                config = config,
                            ).orReturn { error("no connection: $it") }
                    try {
                        assertEquals<Any?>(End.PeerFinished, client.read(Deadline.Within(10.seconds)) { }.fold({ "bytes" }, { it }))
                        closed.await()
                        val answer = client.closeWrite().fold({ "done" }, { it })
                        assertEquals(if (tlsHalfClose == TlsHalfClose.OnTheWire) "done" else HalfCloseNotOnTheWire, answer)
                    } finally {
                        client.closeInBackground()
                    }
                }
            }
        }

    /**
     * RFC 5246 section 7.2.2 and RFC 8446 section 6.2: a record that fails is answered with a fatal alert. A relay changes the last byte of
     * the server's first data under TLS 1.2, whose records say outside what they hold.
     */
    @Test
    fun aRecordThatFailsIsAnsweredWithAnAlert() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotStartNodeTlsServerHere(TlsPeerRulesTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls12)
            try {
                relayed(server.port) { port, sent ->
                    val client =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", port),
                                TlsConfig.Insecure,
                                config = config,
                            ).orReturn { error("no connection: $it") }
                    client.writeAll(BufferFactory.Default.wrap("hi".encodeToByteArray()))
                    val read = client.read(Deadline.Within(10.seconds)) { }.fold({ "bytes" }, { "ended" })
                    assertEquals("ended", read)
                    client.closeInBackground()
                    assertEquals(listOf(DATA, ALERT), typesOf(sent.await()).takeLast(2), "what the client sent last")
                }
            } finally {
                server.close()
            }
        }

    /** RFC 8996: no client of ours offers a version below TLS 1.2. */
    @Test
    fun aClientOffersNoVersionBelowTls12() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val listener = TcpListener.bindLoopback(0, config).orReturn { error("not bound: $it") }
            val heard = CompletableDeferred<ByteArray>()
            coroutineScope {
                val serving =
                    launch(Dispatchers.Default) {
                        listener.serve {
                            heard.complete(firstRecord(this))
                            abort()
                        }
                    }
                val dialing =
                    launch(
                        Dispatchers.Default,
                    ) { TcpConnection.connect(Dial("127.0.0.1", listener.port.number), TlsConfig.Insecure, config = config) }
                val offered = versionsOf(heard.await())
                dialing.join()
                serving.cancelAndJoin()
                assertTrue(TLS12 in offered, "offered: $offered")
                assertEquals(emptyList(), offered.filter { it in 0x0300 until TLS12 }, "offered: $offered")
            }
            listener.stopAccepting()
        }

    private suspend fun firstRecord(from: TcpConnection): ByteArray {
        var heard = ByteArray(0)
        while (heard.size < HEADER || heard.size < HEADER + u16(heard, 3)) heard += from.chunk() ?: error("the client ended in its hello")
        return heard.copyOfRange(HEADER, HEADER + u16(heard, 3))
    }

    /** The versions of a ClientHello: `supported_versions` (43), or the one it names where it has none. */
    private fun versionsOf(hello: ByteArray): List<Int> {
        var at = 4 + 2 + 32
        at += 1 + (hello[at].toInt() and 0xff)
        at += 2 + u16(hello, at)
        at += 1 + (hello[at].toInt() and 0xff)
        at += 2
        while (at < hello.size) {
            if (u16(hello, at) == SUPPORTED_VERSIONS) return (at + 5 until at + 4 + u16(hello, at + 2) step 2).map { u16(hello, it) }
            at += 4 + u16(hello, at + 2)
        }
        return listOf(u16(hello, 4))
    }

    /** Joins a client to [upstream], the server's first data record changed; [block] is given the port and all the client sent, once it ended. */
    private suspend fun relayed(
        upstream: Int,
        block: suspend CoroutineScope.(port: Int, sent: CompletableDeferred<ByteArray>) -> Unit,
    ) = coroutineScope {
        val listener = TcpListener.bindLoopback(0, config).orReturn { error("not bound: $it") }
        val sent = CompletableDeferred<ByteArray>()
        val serving =
            launch(Dispatchers.Default) {
                listener.serve {
                    val front = this
                    val back =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", upstream),
                                ClientTls.Plaintext,
                                config = config,
                            ).orReturn { error("no server: $it") }
                    var all = ByteArray(0)
                    try {
                        coroutineScope {
                            val down = launch { changing(back, front) }
                            while (true) {
                                val bytes = front.chunk() ?: break
                                all += bytes
                                back.writeAll(BufferFactory.Default.wrap(bytes))
                            }
                            down.cancelAndJoin()
                        }
                    } finally {
                        withContext(NonCancellable) { back.closeInBackground() }
                    }
                    // Last: whoever hears it may cancel this.
                    sent.complete(all)
                }
            }
        try {
            block(listener.port.number, sent)
        } finally {
            serving.cancelAndJoin()
            listener.stopAccepting()
        }
    }

    /** Passes [from]'s records on to [to], the last byte of the first data record changed; nothing after that record. */
    private suspend fun changing(
        from: TcpConnection,
        to: TcpConnection,
    ) {
        var held = ByteArray(0)
        while (true) {
            held += from.chunk() ?: return
            while (held.size >= HEADER && held.size >= HEADER + u16(held, 3)) {
                val record = held.copyOf(HEADER + u16(held, 3))
                held = held.copyOfRange(record.size, held.size)
                val isData = record[0].toInt() == DATA
                if (isData) record[record.size - 1] = (record[record.size - 1] + 1).toByte()
                to.writeAll(BufferFactory.Default.wrap(record))
                if (isData) return
            }
        }
    }

    private fun typesOf(records: ByteArray): List<Int> {
        val types = ArrayList<Int>()
        var at = 0
        while (at + HEADER <= records.size) {
            types += records[at].toInt()
            at += HEADER + u16(records, at + 3)
        }
        return types
    }

    private fun u16(
        bytes: ByteArray,
        at: Int,
    ): Int = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    /** The next bytes, or null at the end, however it came. */
    private suspend fun TcpConnection.chunk(): ByteArray? {
        val bytes = read(Deadline.Within(20.seconds)) { copy() }.fold({ it }, { return null })
        return bytes.readByteArray(bytes.remaining()).also { bytes.freeIfNeeded() }
    }

    private companion object {
        const val HEADER = 5
        const val ALERT = 21
        const val DATA = 23
        const val SUPPORTED_VERSIONS = 43
        const val TLS12 = 0x0303
    }
}
