package com.ditchoom.socket.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.read
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A TLS connection read and written at once: OpenSSL's connection is one state, which two threads must not share at once. */
class LinuxTlsDuplexTests {
    @Test
    fun aReadAndAWriteAtOnceNeverFailEachOther() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                ClientSocket
                    .connect(
                        "127.0.0.1",
                        server.port,
                        (TransportConfig.Default.withConnectTimeout(10.seconds)).withTls(TlsConfig.Insecure),
                    ) {
                        val socket = this
                        coroutineScope {
                            val echoed =
                                async(Dispatchers.Default) {
                                    var total = 0
                                    while (total < MESSAGES * SIZE) {
                                        val got = assertIs<ReadResult.Data>(socket.read(30.seconds))
                                        total += got.buffer.remaining()
                                        got.buffer.freeIfNeeded()
                                    }
                                    total
                                }
                            launch(Dispatchers.Default) {
                                val message = BufferFactory.Default.allocate(SIZE)
                                repeat(MESSAGES) {
                                    message.resetForWrite()
                                    repeat(SIZE) { message.writeByte(7) }
                                    message.resetForRead()
                                    while (message.hasRemaining()) socket.write(message, 30.seconds)
                                }
                            }
                            assertEquals(MESSAGES * SIZE, echoed.await())
                        }
                    }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    /** A read that runs out its own deadline says so: it is not a failed handshake. */
    @Test
    fun aTlsReadThatRunsOutItsDeadlineTimesOut() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                ClientSocket
                    .connect(
                        "127.0.0.1",
                        server.port,
                        (TransportConfig.Default.withConnectTimeout(10.seconds)).withTls(TlsConfig.Insecure),
                    ) {
                        val socket = this
                        assertFailsWith<SocketTimeoutException> { socket.read(300.milliseconds) }
                    }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    private companion object {
        const val MESSAGES = 20_000
        const val SIZE = 200
    }
}
