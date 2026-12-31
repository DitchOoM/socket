@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.queue
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A write that reported success arrives when the peer reads, even when the block (or the server's handler) that wrote it ends the
 * connection by returning: leaving a block is a graceful close, and a graceful close sends what is owed first. Over a real
 * loopback on every engine, plain and TLS, for a server that writes and returns and for a client that writes and leaves its block,
 * for one small message, one of 1 MiB and a burst of 1000 small ones. The reader reads to the peer's end and counts every byte.
 */
class LastWriteDeliveryTests {
    /** [count] messages of [size] bytes; message i is [size] bytes of `i.toByte()`. */
    private class Messages(
        val count: Int,
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(size) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = error("never decoded: the reader counts bytes")

        val total: Long get() = count.toLong() * size
    }

    private val small = Messages(1, 5)
    private val megabyte = Messages(1, 1024 * 1024)
    private val burst = Messages(1000, 64)

    /** Writes every message with the codec and returns without flush or close: the block's or handler's end is the only close. */
    private suspend fun TcpConnection.sendAll(messages: Messages) {
        for (i in 0 until messages.count) queue(i, messages).orReturn { fail("write $i failed: $it") }
    }

    /** Reads to the peer's end: the bytes counted, each one checked against the message it belongs to. */
    private suspend fun TcpConnection.readToTheEnd(messages: Messages): Long {
        var position = 0L
        while (true) {
            val chunk = readCopyOrNull(Deadline.Within(20.seconds)) ?: return position
            while (chunk.hasRemaining()) {
                assertEquals((position / messages.size).toByte(), chunk.readByte(), "byte $position")
                position++
            }
            chunk.freeIfNeeded()
        }
    }

    private fun client() =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
            tls = TlsConfig.Insecure,
        )

    /** A plaintext or TLS server on loopback answering with [handler]; a platform without server TLS records a skip and runs nothing. */
    private suspend fun withServer(
        tls: Boolean,
        handler: suspend TcpConnection.() -> Unit,
        block: suspend CoroutineScope.(port: Int) -> Unit,
    ) {
        if (tls) {
            withTlsServer(LastWriteDeliveryTests::class, handler = handler, block = block)
            return
        }
        val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        try {
            coroutineScope {
                val serving = launch(Dispatchers.Default) { server.serve(handler = handler) }
                try {
                    block(server.port.number)
                } finally {
                    serving.cancelAndJoin()
                }
            }
        } finally {
            server.stopAccepting()
        }
    }

    private fun serverWritesAndReturns(
        tls: Boolean,
        messages: Messages,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        if (!tcpAvailable()) return@runTestNoTimeSkipping
        withServer(tls, handler = { sendAll(messages) }) { port ->
            val read =
                if (tls) {
                    connectTcp(Dial(LOOPBACK_V4, port), client()) { readToTheEnd(messages) }
                } else {
                    connectTcp(Dial(LOOPBACK_V4, port), ClientTls.Plaintext) { readToTheEnd(messages) }
                }.orReturn { fail("no connection: $it") }
            assertEquals(messages.total, read, "bytes the client read before the server's end")
        }
    }

    private fun clientWritesAndLeaves(
        tls: Boolean,
        messages: Messages,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        if (!tcpAvailable()) return@runTestNoTimeSkipping
        val got = CompletableDeferred<Long>()
        withServer(tls, handler = { got.complete(readToTheEnd(messages)) }) { port ->
            val _ =
                if (tls) {
                    connectTcp(Dial(LOOPBACK_V4, port), client()) { sendAll(messages) }
                } else {
                    connectTcp(Dial(LOOPBACK_V4, port), ClientTls.Plaintext) { sendAll(messages) }
                }.orReturn { fail("no connection: $it") }
            assertEquals(messages.total, withTimeout(30.seconds) { got.await() }, "bytes the server read before the client's end")
        }
    }

    /** The same two shapes on the test network: it must behave as the real engines do (see the class's tests above). */
    private fun fakeServerWritesAndReturns(messages: Messages) =
        runTest {
            val net = FakeNetwork(this)
            net.host("last.test") {
                launch {
                    val _ =
                        net.bindTcp(
                            BindTo.anyAddress(Port(9101)),
                            ServerTls.Plaintext,
                            config = net.config(),
                        ) { serve { sendAll(messages) } }
                }
            }
            val read =
                net
                    .connectTcp(Dial("last.test", 9101), ClientTls.Plaintext, config = net.config()) { readToTheEnd(messages) }
                    .orReturn { fail("no connection: $it") }
            assertEquals(messages.total, read, "bytes the client read before the server's end")
        }

    private fun fakeClientWritesAndLeaves(messages: Messages) =
        runTest {
            val net = FakeNetwork(this)
            val got = CompletableDeferred<Long>()
            net.host("last.test") {
                launch {
                    val _ =
                        net.bindTcp(BindTo.anyAddress(Port(9101)), ServerTls.Plaintext, config = net.config()) {
                            serve { got.complete(readToTheEnd(messages)) }
                        }
                }
            }
            val _ =
                net
                    .connectTcp(Dial("last.test", 9101), ClientTls.Plaintext, config = net.config()) {
                        sendAll(messages)
                    }.orReturn { fail("no connection: $it") }
            assertEquals(messages.total, got.await(), "bytes the server read before the client's end")
        }

    @Test fun fakeServerSmall() = fakeServerWritesAndReturns(small)

    @Test fun fakeServerMegabyte() = fakeServerWritesAndReturns(megabyte)

    @Test fun fakeServerBurst() = fakeServerWritesAndReturns(burst)

    @Test fun fakeClientSmall() = fakeClientWritesAndLeaves(small)

    @Test fun fakeClientMegabyte() = fakeClientWritesAndLeaves(megabyte)

    @Test fun fakeClientBurst() = fakeClientWritesAndLeaves(burst)

    @Test fun serverSmallPlain() = serverWritesAndReturns(false, small)

    @Test fun serverMegabytePlain() = serverWritesAndReturns(false, megabyte)

    @Test fun serverBurstPlain() = serverWritesAndReturns(false, burst)

    @Test fun serverSmallTls() = serverWritesAndReturns(true, small)

    @Test fun serverMegabyteTls() = serverWritesAndReturns(true, megabyte)

    @Test fun serverBurstTls() = serverWritesAndReturns(true, burst)

    @Test fun clientSmallPlain() = clientWritesAndLeaves(false, small)

    @Test fun clientMegabytePlain() = clientWritesAndLeaves(false, megabyte)

    @Test fun clientBurstPlain() = clientWritesAndLeaves(false, burst)

    @Test fun clientSmallTls() = clientWritesAndLeaves(true, small)

    @Test fun clientMegabyteTls() = clientWritesAndLeaves(true, megabyte)

    @Test fun clientBurstTls() = clientWritesAndLeaves(true, burst)
}
