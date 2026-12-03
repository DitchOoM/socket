package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.PinnedRadioUnavailableException
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A pinned connect whose radio never answers ends at the connect's one deadline as its radio not attached, every time:
 * the radio's wait keeps no timer of its own that could race it.
 */
class CorePinnedRadioDeadlineTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aRadioThatNeverAnswersEndsTheConnectAtItsDeadlineEveryTime() =
        recordedBlocking {
            repeat(ROUNDS) { round ->
                val bounds = CopyOnWriteArrayList<Duration>()
                // As Android's request does: unanswered, it answers NotAttached once the bound it was given passes.
                val silent =
                    RadioSource.Pinnable(setOf(NetworkKind.Cellular)) {
                        RadioRequest(
                            answer = { bound ->
                                bounds += bound
                                delay(bound)
                                RadioAnswer.Unavailable(PinnedRadioUnavailable.NotAttached(bound))
                            },
                            release = {},
                        )
                    }
                val ended = assertFailsWith<PinnedRadioUnavailableException>("round $round") { withTimeout(HANG_GUARD) { connect(silent) } }
                assertEquals(NetworkKind.Cellular, ended.radio, "round $round")
                assertIs<PinnedRadioUnavailable.NotAttached>(ended.reason, "round $round")
                assertEquals(listOf(Duration.INFINITE), bounds.toList(), "round $round: the radio's wait has no bound of its own")
            }
        }

    private suspend fun connect(radios: RadioSource): CoreClient =
        withContext(Dispatchers.IO) {
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = RIG_LOOPBACK,
                port = UNUSED_PORT,
                serverName = "localhost",
                options = coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Cellular)),
                factory = BufferFactory.network(),
                api = platformQuicheApi(),
                deadline = ConnectDeadline.after(TIMEOUT),
                readPolicy = ReadPolicy.Bounded(TIMEOUT),
                writePolicy = WritePolicy.Bounded(TIMEOUT),
                loops = loops,
                flight = TEST_FLIGHT,
                access = AccessGuard.Unguarded,
                radios = radios,
            )
        }

    private companion object {
        const val UNUSED_PORT = 9
        const val ROUNDS = 3
        val TIMEOUT = 1.seconds
        val HANG_GUARD = 20.seconds
    }
}
