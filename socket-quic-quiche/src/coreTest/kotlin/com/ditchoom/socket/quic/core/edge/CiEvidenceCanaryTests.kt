package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** THROWAWAY (a5/ci-evidence proof run only): two deliberate reds, one whose bundle names its cause and one that does not. */
class CiEvidenceCanaryTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun canaryRedWithAPeerClose(): Unit =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(0x1AB)) }) { port ->
                    val pinned = coreTestOptions.copy(serverCertificateHashes = listOf(served.hash))
                    val connection = connectCore(port, loops = loops, options = pinned).connection
                    withTimeout(10.seconds) { connection.state.first { it is ConnectionPhase.Closed } }
                }
            }
            fail("canary: deliberately red after the server closed with an application error")
        }

    @Test
    fun canaryRedWithNoCause(): Unit =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(served, onConnection = { }) { port ->
                    val pinned = coreTestOptions.copy(serverCertificateHashes = listOf(served.hash))
                    val client = connectCore(port, loops = loops, options = pinned)
                    client.connection.close(QuicError.NoError)
                    withTimeout(10.seconds) { client.connection.state.first { it is ConnectionPhase.Closed } }
                }
            }
            fail("canary: deliberately red with nothing in the bundle that names a cause")
        }
}
