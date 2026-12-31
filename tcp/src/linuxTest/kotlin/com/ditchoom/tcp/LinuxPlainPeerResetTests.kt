@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.cinterop.staticCFunction
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import platform.posix.SIGPIPE
import platform.posix.signal
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

/** SIGPIPEs this process received while [LinuxPlainPeerResetTests] counted them. */
private val plainSigpipes = AtomicInt(0)

/**
 * A plain (no TLS) connection whose peer reset it must not raise SIGPIPE: Kotlin/Native leaves the signal at its default,
 * which ends the process with no output, where the JVM ignores it. Once a read has taken the reset, the socket's next write
 * is EPIPE, and the write must answer that as a failure: its io_uring send names `MSG_NOSIGNAL`. The handler counts the
 * signal, so a regression is a red assertion here and not a dead test binary.
 */
class LinuxPlainPeerResetTests {
    @Test
    fun writingAPlainSocketWhosePeerResetRaisesNoSigpipe() =
        runTestNoTimeSkipping {
            val previous = signal(SIGPIPE, staticCFunction { _: Int -> plainSigpipes.incrementAndGet().let {} })
            plainSigpipes.value = 0
            try {
                val listener = RawListener.open()
                try {
                    val accepting = async { listener.accept() }
                    connectTcp(
                        Dial("127.0.0.1", listener.port),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ) {
                        val connection = this
                        val peer = withTimeout(RAW_HANG_GUARD) { accepting.await() }
                        peer.reset()
                        assertFails { connection.readString(deadline = 5.seconds) }
                        assertFails { connection.write { writeText("after the reset") }.orThrow() }
                    }.orReturn { error("no connection: $it") }
                } finally {
                    listener.close()
                }
                assertEquals(0, plainSigpipes.value, "SIGPIPEs raised by a write to a reset plain connection")
            } finally {
                signal(SIGPIPE, previous)
            }
        }

    /**
     * Two buffers written together leave in one `sendmsg`, a call of its own beside the lone `send`. The peer closes, the
     * first write meets the closed socket and is answered with a reset, and the gather comes once that reset is here.
     */
    @Test
    fun aGatheredWriteToAPeerThatHasGoneRaisesNoSigpipe() =
        runTestNoTimeSkipping {
            val previous = signal(SIGPIPE, staticCFunction { _: Int -> plainSigpipes.incrementAndGet().let {} })
            plainSigpipes.value = 0
            try {
                val listener = RawListener.open()
                try {
                    val accepting = async { listener.accept() }
                    connectTcp(
                        Dial("127.0.0.1", listener.port),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ) {
                        withTimeout(RAW_HANG_GUARD) { accepting.await() }.close()
                        val socket = socketConnectedTo(listener.port)
                        write { writeText("answered with a reset") }.orThrow()
                        awaitReset(socket)
                        val header = "header".toReadBuffer()
                        val body = "body".toReadBuffer()
                        assertFails { writeTogetherOrThrow(listOf(header, body), 5.seconds) }
                    }.orReturn { error("no connection: $it") }
                } finally {
                    listener.close()
                }
                assertEquals(0, plainSigpipes.value, "SIGPIPEs raised by a gathered write to a peer that has gone")
            } finally {
                signal(SIGPIPE, previous)
            }
        }
}
