@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.Dial
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.readEach
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.net.connect
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val AppReplay.ticker: Ticker
    get() = Ticker({ dial -> net.connect(dial, ClientTls.Plaintext, config = config) }, { currentTime })

/** The frames and the times the recording of [TickerPushes] holds: what every replay must come to. */
private val Recorded =
    Ticks(
        frames = TickerPushes.map { it.text },
        arrivedAt = listOf(100L, 140L, 390L, 400L),
    )

private val TickerBytes: Int = TickerPushes.sumOf { frame(it.text).length }

private suspend fun TestScope.replayTicker(
    file: PlatformBuffer,
    peer: TcpPeer = TcpPeer.Default,
    body: suspend AppReplay.() -> Unit,
) = replayApp(recordingOf(file), peer, realBytes = RealBytes.Allow, body = body)

class TcpReplayTests {
    @Test
    fun theRecordingHoldsWhatTheAppWasToldAndWhenItWasTold() =
        runTest {
            var ticks: Ticks? = null
            val file = recordTicker { ticks = it.run() }
            assertEquals(Recorded, ticks)
            file.freeNativeMemory()
        }

    @Test
    fun theAppGetsTheRecordedStreamAtTheRecordedTimes() =
        runTest {
            val file = recordTicker()
            replayTicker(file) { assertEquals(Recorded, ticker.run()) }
            file.freeNativeMemory()
        }

    @Test
    fun aReplayTakesNoRealTimeAndTheAnswersWaitForTheQuestion() =
        runTest {
            val file = recordTicker()
            // The app subscribes a minute late: the first frame is its recorded 100 ms after the subscription, never before it.
            replayTicker(file) {
                val before = currentTime
                assertEquals(Recorded, ticker.run(subscribeAfter = 60.seconds))
                assertEquals(60_400L, currentTime - before)
            }
            file.freeNativeMemory()
        }

    @Test
    fun theSameStreamCutAtEveryByteBoundaryReachesTheSamePoint() =
        runTest {
            val file = recordTicker()
            for (offset in 1L until TickerBytes) {
                replayTicker(file, TcpPeer.Default.withCutAt(offset)) {
                    val ticks = ticker.run()
                    assertEquals(Recorded.frames, ticks.frames, "cut at byte $offset")
                }
            }
            file.freeNativeMemory()
        }

    @Test
    fun everyByteAsAReadOfItsOwnReachesTheSamePoint() =
        runTest {
            val file = recordTicker()
            replayTicker(file, TcpPeer.Default.withEveryByteCut()) { assertEquals(Recorded.frames, ticker.run().frames) }
            file.freeNativeMemory()
        }

    @Test
    fun aPlantedParserBugIsInvisibleAsRecordedAndTurnsTheReplayRedAtACut() =
        runTest {
            val file = recordTicker()
            // As recorded the bug hides: every frame came as a read of its own.
            replayTicker(file) { assertEquals(Recorded.frames, ticker.runBuggy().frames) }
            // Cut inside a header or a body, the same recording turns it red, for every boundary that is inside a frame.
            var red = 0
            var boundary = 0L
            for (push in TickerPushes) {
                val size = frame(push.text).length.toLong()
                for (inside in 1 until size) {
                    val offset = boundary + inside
                    val failed =
                        try {
                            replayTicker(
                                file,
                                TcpPeer.Default.withCutAt(offset),
                            ) { assertEquals(Recorded.frames, ticker.runBuggy().frames) }
                            false
                        } catch (e: Throwable) {
                            true
                        }
                    assertTrue(failed, "the planted bug went unseen at byte $offset")
                    red++
                }
                boundary += size
            }
            assertEquals(TickerBytes - TickerPushes.size, red)
            file.freeNativeMemory()
        }

    @Test
    fun anAppThatConnectsMoreOftenThanRecordedFailsEvenWhenItCatchesTheError() =
        runTest {
            val file = recordTicker()
            val failed =
                assertFailsWith<AppReplayFailed> {
                    replayTicker(file) {
                        assertEquals(Recorded, ticker.run())
                        // The second connection is not in the recording; the app takes whatever happens as an answer.
                        val _ = runCatching { ticker.run() }
                    }
                }
            assertTrue("connected more often" in failed.message.orEmpty() || "connection 2" in failed.message.orEmpty(), failed.message)
            file.freeNativeMemory()
        }

    @Test
    fun anAppThatNeverSendsWhatTheRecordingSentFailsAndSaysWhatWasMissing() =
        runTest {
            val file = recordTicker()
            val failed =
                assertFailsWith<AppReplayFailed> {
                    replayTicker(file, TcpPeer.Default.withPatience(2.seconds)) {
                        // It connects and says nothing: the recording had sent SUB before the first frame.
                        val socket =
                            net
                                .connect(
                                    Dial(TICKER_HOST, TICKER_PORT),
                                    ClientTls.Plaintext,
                                    config = config,
                                ).fold({ it }, { error("not connected") })
                        val _ = runCatching { socket.readEach { skip() } }
                    }
                }
            assertTrue("4 bytes less" in failed.message.orEmpty(), failed.message)
            file.freeNativeMemory()
        }

    @Test
    fun aRecordedConnectionThatTheAppNeverMakesIsListed() =
        runTest {
            val file = recordTicker()
            replayTicker(file) {
                assertEquals(listOf("tcp $TICKER_ADDRESS connection 1"), calls.unmade)
            }
            file.freeNativeMemory()
        }
}
