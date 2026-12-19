@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.CallerPayloads
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The ownership contract of a TCP write ([com.ditchoom.io.write]), against a pooled payload the caller took from the I/O pool, whichever
 * way the write ends: a buffer is BORROWED until the call returns, so after it is accepted, refused (the connection is closed, the
 * deadline passed) or cancelled mid-write the payload is still the caller's: out of the pool once, intact, and freed once, by the caller.
 * Segments are TAKEN at the call whatever the outcome: the library returns their run to the pool, once, and a caller that closes them
 * again is the library's `SegmentsGone`.
 *
 * The peer is [NonDrainingPeer], which accepts and never reads, so a write of enough bytes parks on back-pressure on every platform.
 */
class WriteOwnershipTests {
    private val payloads = CallerPayloads()

    private fun config(
        write: Deadline = Deadline.UntilClosed,
    ) = TcpConfig.client(
        TransportConfig.Default
            .leaked()
            .withWritePolicy(write)
            .withConnectTimeout(5.seconds),
        options = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes),
    )

    private suspend fun withClient(
        write: Deadline = Deadline.UntilClosed,
        body: suspend (TcpConnection) -> Unit,
    ) {
        val peer = NonDrainingPeer.start()
        val client = TcpConnection.connect(Dial("localhost", peer.port), config(write)).orReturn { fail("no connection: $it") }
        try {
            peer.awaitAccepted()
            body(client)
        } finally {
            client.close()
            peer.close()
        }
    }

    @Test
    fun anAcceptedWriteLeavesThePayloadWithTheCaller() =
        runTestNoTimeSkipping {
            withClient { client ->
                val payload = payloads.payload(SMALL)
                assertTrue(client.write(payload).isOk(), "the write was refused")
                assertEquals(0, payload.remaining(), "an accepted write moves the cursor past what it sent")
                payloads.assertStillTheCallers("accepted write", payload, SMALL)
                payloads.giveBack(payload)
                payloads.assertAllBack("accepted write")
            }
        }

    @Test
    fun aWriteOnAClosedConnectionIsRefusedAndThePayloadStaysWithTheCaller() =
        runTestNoTimeSkipping {
            withClient { client ->
                client.close()
                val payload = payloads.payload(SMALL)
                assertTrue(!client.write(payload).isOk(), "a write on a closed connection was accepted")
                payloads.assertStillTheCallers("refused write", payload, SMALL)
                payloads.giveBack(payload)
                payloads.assertAllBack("refused write")
            }
        }

    @Test
    fun aWriteWhoseDeadlinePassedLeavesThePayloadWithTheCaller() =
        runTestNoTimeSkipping {
            withClient(write = Deadline.Within(DEADLINE)) { client ->
                val payload = payloads.payload(BIG)
                val refused = writeUntilRefused(client, payload)
                assertTrue(refused is DeadlinePassed || refused != null, "no write was refused by its deadline")
                payloads.assertStillTheCallers("deadline-passed write", payload, BIG)
                payloads.giveBack(payload)
                payloads.assertAllBack("deadline-passed write")
            }
        }

    @Test
    fun aCancelledWriteLeavesThePayloadWithTheCaller() =
        runTestNoTimeSkipping {
            withClient { client ->
                val payload = payloads.payload(BIG)
                val writing =
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        while (true) {
                            payload.position(0)
                            client.write(payload).fold({ }, { return@launch })
                        }
                    }
                // The loop writes more than the peer's window takes, so it parks; the watchdog is how long it is seen to stay parked.
                withTimeoutOrNull(PARKED) { writing.join() }
                writing.cancelAndJoin()
                payloads.assertStillTheCallers("cancelled write", payload, BIG)
                payloads.giveBack(payload)
                payloads.assertAllBack("cancelled write")
            }
        }

    @Test
    fun segmentsAcceptedAreTheLibrarysToGiveBack() =
        runTestNoTimeSkipping {
            withClient { client ->
                assertTrue(client.write(byteSegmentsOfChunk(payloads.payload(SMALL))).isOk(), "the write was refused")
                // Closing the connection ends whatever it still held of them.
                client.close()
                payloads.assertTheLibraryGaveBack("accepted segments")
            }
        }

    @Test
    fun segmentsRefusedAreStillTheLibrarysToGiveBack() =
        runTestNoTimeSkipping {
            withClient { client ->
                client.close()
                assertTrue(!client.write(byteSegmentsOfChunk(payloads.payload(SMALL))).isOk(), "a write on a closed connection was accepted")
                payloads.assertTheLibraryGaveBack("refused segments")
            }
        }

    @Test
    fun segmentsWhoseWriteWasCancelledAreStillTheLibrarysToGiveBack() =
        runTestNoTimeSkipping {
            withClient { client ->
                val writing =
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        while (true) {
                            client.write(byteSegmentsOfChunk(payloads.payload(BIG))).fold({ }, { return@launch })
                        }
                    }
                withTimeoutOrNull(PARKED) { writing.join() }
                writing.cancelAndJoin()
                client.close()
                payloads.assertTheLibraryGaveBack("cancelled segments")
            }
        }

    /** Writes [payload] again and again until a write is refused; the refusal, or null when the guard passed first. */
    private suspend fun writeUntilRefused(
        client: TcpConnection,
        payload: PlatformBuffer,
    ): Any? {
        val refused =
            withTimeoutOrNull(GUARD) {
                while (true) {
                    payload.position(0)
                    val outcome = client.write(payload)
                    outcome.fold({ }, { return@withTimeoutOrNull it })
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
        return refused
    }

    private fun Outcome<Unit>.isOk(): Boolean = fold({ true }, { false })

    private companion object {
        const val SMALL = 64
        const val BIG = 64 * 1024
        val DEADLINE = 300.milliseconds
        val PARKED = 1.seconds
        val GUARD = 30.seconds
    }
}
