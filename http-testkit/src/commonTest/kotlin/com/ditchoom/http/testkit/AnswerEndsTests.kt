@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.http
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.AppFiles
import com.ditchoom.testkit.app.AppRecorded
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private fun AppReplay.shop(): Shop {
    val owner = ConnectionScope(backgroundScope, config)
    val http: HttpOrigin = owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin, settings = HttpSettings.Default)
    return Shop(http)
}

private fun Outcome<String, Failure>.text(): String = fold({ it }, { error("the call failed: $it") })

private fun Outcome<String, Failure>.failure(): String = fold({ error("the call answered: $it") }, { it.toString() })

/** Three reads of a body, 50 ms apart. */
private val Streamed =
    mapOf("POST /orders" to Canned(status = 201, chunks = listOf("aa", "bb", "cc"), gap = 50.milliseconds))

private val Whole = mapOf("GET /orders?page=1" to Canned(body = "one", wait = 120.milliseconds))

private suspend fun TestScope.replayAs(
    file: com.ditchoom.buffer.PlatformBuffer,
    peer: HttpPeer = HttpPeer.Default,
    body: suspend AppReplay.() -> Unit,
) = replayApp(recordingOf(file), peer, realBytes = RealBytes.Allow, body = body)

class AnswerEndsTests {
    @Test
    fun anAnswerTheRecordingFinishedIsServedInItsPiecesAtTheirTimes() =
        runTest {
            val file = recordShop(Streamed) { it.place("{}").text() }
            replayAs(file) {
                val before = currentTime
                assertEquals("aabbcc", shop().place("{}").text())
                assertEquals(150L, currentTime - before)
            }
        }

    @Test
    fun anAnswerCutByTheRecordedLossIsCutThereAndTheAppSeesTheSameFailure() =
        runTest {
            val net = cannedNetwork(Streamed.mapValues { Canned(201, chunks = it.value.chunks, gap = it.value.gap, finishes = false) })
            lateinit var recordedFailure: String
            val file =
                recordShop(Streamed, net) { shop ->
                    launch {
                        delay(175.milliseconds)
                        net.changeNetwork()
                    }
                    recordedFailure = shop.place("{}").failure()
                }
            replayAs(file) {
                val before = currentTime
                val failure = shop().place("{}").failure()
                assertEquals(recordedFailure, failure)
                assertEquals(150L, currentTime - before, "the loss comes right after the last piece the recording holds")
            }
        }

    @Test
    fun anAnswerCutAtEveryBodyPieceFailsTheCallAtThatPiece() =
        runTest {
            val file = recordShop(Streamed) { it.place("{}").text() }
            val failures = ArrayList<String>()
            for (pieces in 0 until 3) {
                replayAs(file, HttpPeer.Default.withAnswersCutAfter(pieces)) {
                    val before = currentTime
                    failures += shop().place("{}").failure()
                    // The head comes with the first piece, so a cut after none is at that moment too.
                    assertEquals(maxOf(pieces, 1) * 50L, currentTime - before, "cut after $pieces piece(s)")
                }
            }
            assertEquals(3, failures.size)
            // After every piece is the whole answer.
            replayAs(file, HttpPeer.Default.withAnswersCutAfter(3)) { assertEquals("aabbcc", shop().place("{}").text()) }
        }

    @Test
    fun theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo() =
        runTest {
            val files = ScrubbedFiles()
            val saved =
                recordAppOn(cannedNetwork(Streamed), pathOf("streamed.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) {
                    val owner = ConnectionScope(backgroundScope, config)
                    val http = owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin, settings = httpSettings)
                    Shop(http).place("{}").text()
                }
            assertIs<AppRecorded.Saved>(saved)
            val file = files.written.getValue("streamed.rec")
            for (pieces in 0 until 3) {
                replayApp(RecordingSource { file.also { it.position(0) } }, HttpPeer.Default.withAnswersCutAfter(pieces)) {
                    shop().place("{}").failure()
                }
            }
            replayApp(RecordingSource { file.also { it.position(0) } }, HttpPeer.Default) {
                val before = currentTime
                assertEquals("aabbcc", shop().place("{}").text())
                assertEquals(150L, currentTime - before)
            }
        }

    @Test
    fun slowNetworkConditionsApplyToTheSameFile() =
        runTest {
            val file = recordShop(Whole) { it.orders(1).text() }
            var fast = 0L
            replayAs(file) {
                val before = currentTime
                assertEquals("one", shop().orders(1).text())
                fast = currentTime - before
            }
            replayAs(file) {
                net.path(oneWay = 300.milliseconds)
                val before = currentTime
                assertEquals("one", shop().orders(1).text())
                assertTrue(currentTime - before >= fast + 600L, "300 ms each way is at least 600 ms more than $fast")
            }
        }

    @Test
    fun offlineInTheMiddleOfACallFailsItAndTheCallIsStillTheRecordingsWhenTheNetworkIsBack() =
        runTest {
            val file = recordShop(Whole) { it.orders(1).text() }
            replayAs(file) {
                val shop = shop()
                launch {
                    delay(60.milliseconds)
                    net.offline()
                }
                val failed = shop.orders(1)
                assertTrue(failed.fold({ false }, { true }), "cut at 60 ms of its 120")
                net.online()
                assertEquals("one", shop.orders(1).text())
            }
        }

    @Test
    fun aNetworkChangeInTheMiddleOfACallLetsTheAppsRetryBeAnsweredByTheSameRecordedCall() =
        runTest {
            val file = recordShop(Whole) { it.orders(1).text() }
            replayAs(file) {
                val shop = shop()
                launch {
                    delay(60.milliseconds)
                    net.changeNetwork()
                }
                val outcome = shop.orders(1)
                val again = outcome.fold({ it }, { shop.orders(1).text() })
                assertEquals("one", again)
                assertIs<String>(again)
            }
        }
}

/** Files in memory: what `recordApp` wrote. */
internal class ScrubbedFiles : AppFiles {
    val written = LinkedHashMap<String, PlatformBuffer>()

    override val rawDirectory: FilePath = pathOf("scratch/raw")

    override fun write(
        path: FilePath,
        bytes: ReadBuffer,
    ): Boolean {
        val copy = BufferFactory.managed().allocate(maxOf(1, bytes.remaining()).bytes)
        copy.write(bytes.slice())
        copy.resetForRead()
        written[path.text] = copy
        return true
    }
}
