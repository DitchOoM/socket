@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.http
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.AppProblem
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.AppReplayFailed
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.RealBytesRefused
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val canned =
    mapOf(
        "GET /orders?page=1" to Canned(body = "one", wait = 120.milliseconds),
        "GET /orders?page=2" to Canned(body = "two", wait = 40.milliseconds),
    )

/** The app of every test: its client built the way an app does, on the transport the replay gives. */
private fun AppReplay.shop(settings: HttpSettings = HttpSettings.Default): Shop {
    val owner = ConnectionScope(backgroundScope, config)
    val http: HttpOrigin = owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin, settings = settings)
    return Shop(http)
}

private val AppReplayFailed.text: String get() = message.orEmpty()

private fun Outcome<String, Failure>.text(): String = fold({ it }, { error("the call failed: $it") })

class AppReplayTests {
    @Test
    fun oneCallWithTheDefaultSettingsTakes120MillisecondsOfVirtualTime() =
        runTest {
            val file = recordShop(canned) { it.orders(1).text() }
            appReplayAs(file) {
                val before = currentTime
                assertEquals("one", shop().orders(1).text())
                assertEquals(120L, currentTime - before)
            }
        }

    @Test
    fun theSameCallsInAnotherOrderAreAnswered() =
        runTest {
            val file =
                recordShop(canned) {
                    it.orders(1).text()
                    it.orders(2).text()
                }
            appReplayAs(file) {
                val shop = shop()
                assertEquals("two", shop.orders(2).text())
                assertEquals("one", shop.orders(1).text())
            }
        }

    @Test
    fun parallelCallsFinishInTheirRecordedTimes() =
        runTest {
            val file =
                recordShop(canned) {
                    it.orders(1).text()
                    it.orders(2).text()
                }
            appReplayAs(file) {
                val shop = shop()
                val before = currentTime
                val one = async { shop.orders(1).text() }
                val two = async { shop.orders(2).text() }
                assertEquals("two", two.await())
                assertEquals(40L, currentTime - before)
                assertEquals("one", one.await())
                assertEquals(120L, currentTime - before)
            }
        }

    @Test
    fun theSameCallAgainIsAnsweredInRecordedOrderAndOneMoreFails() =
        runTest {
            val file =
                recordShop(
                    mapOf("GET /orders?page=1" to Canned(body = "first")),
                ) {
                    it.orders(1).text()
                    it.orders(1).text()
                }
            appReplayAs(file) {
                val shop = shop()
                assertEquals("first", shop.orders(1).text())
                assertEquals("first", shop.orders(1).text())
            }
            val failed =
                assertFailsWith<AppReplayFailed> {
                    appReplayAs(file) {
                        val shop = shop()
                        shop.orders(1).text()
                        shop.orders(1).text()
                        shop.orders(1)
                    }
                }
            assertIs<AppProblem.UnknownCall>(failed.problems.single())
            assertTrue("recorded 2 time(s), asked once more" in failed.text, failed.message)
            // An app that polls is answered with the last answer again.
            replayApp(recordingOf(file), HttpPeer.Default.withRepeats(Repeats.LastAnswer), realBytes = RealBytes.Allow) {
                val shop = shop()
                repeat(5) { assertEquals("first", shop.orders(1).text()) }
            }
        }

    @Test
    fun anUnknownCallFailsTheTestEvenWhenTheAppCatchesIt() =
        runTest {
            val file = recordShop(canned) { it.orders(1).text() }
            var shown = ""
            val failed =
                assertFailsWith<AppReplayFailed> {
                    appReplayAs(file) {
                        val shop = shop()
                        // The app handles the failure and shows "try again": the test must not pass for it.
                        shown = shop.orders(2).fold({ "got $it" }, { "try again" })
                        shown += " / ${shop.orders(1).fold({ it }, { "try again" })}"
                    }
                }
            val problem = assertIs<AppProblem.UnknownCall>(failed.problems.single())
            assertEquals("$SHOP_ADDRESS GET /orders?page=2", problem.asked)
            assertEquals("$SHOP_ADDRESS GET /orders?page=1", problem.closest)
            assertTrue(problem.differences.single().startsWith("query page: recorded \"1\", asked \"2\""), "${problem.differences}")
            assertTrue("closest:" in failed.text && "GET /orders?page=1" in failed.text, failed.message)
        }

    @Test
    fun theRequestBodyMustMatchUnlessAFieldIsIgnoredByName() =
        runTest {
            val file =
                recordShop(mapOf("POST /orders" to Canned(status = 201, body = "made"))) {
                    it.place("""{"item":"tea","requestId":"r-1"}""").text()
                }
            // Another field order is the same body.
            appReplayAs(file) { assertEquals("made", shop().place("""{"requestId":"r-1","item":"tea"}""").text()) }
            // A different value is a wrong POST, which is the bug people want to catch.
            val wrong = assertFailsWith<AppReplayFailed> { appReplayAs(file) { shop().place("""{"item":"coffee","requestId":"r-1"}""") } }
            val problem = assertIs<AppProblem.UnknownCall>(wrong.problems.single())
            assertTrue(problem.differences.single().startsWith("body:"), "${problem.differences}")
            // A generated id is named, and then ignored.
            replayApp(recordingOf(file), HttpPeer.Default.withIgnoredJson("requestId"), realBytes = RealBytes.Allow) {
                assertEquals("made", shop().place("""{"item":"tea","requestId":"r-99"}""").text())
            }
        }

    @Test
    fun aQueryParameterIsIgnoredByNameToo() =
        runTest {
            val file = recordShop(mapOf("GET /orders?page=1&ts=1" to Canned(body = "one"))) { it.get("/orders?page=1&ts=1").text() }
            assertFailsWith<AppReplayFailed> { appReplayAs(file) { shop().get("/orders?ts=2&page=1") } }
            replayApp(recordingOf(file), HttpPeer.Default.withIgnoredQuery("ts"), realBytes = RealBytes.Allow) {
                assertEquals("one", shop().get("/orders?ts=2&page=1").text())
            }
        }

    @Test
    fun recordedCallsNeverMadeAreOnlyListedAndAssertAllCallsMadeMakesThemFail() =
        runTest {
            val file =
                recordShop(canned) {
                    it.orders(1).text()
                    it.orders(2).text()
                }
            appReplayAs(file) {
                assertEquals("one", shop().orders(1).text())
                assertEquals(listOf("$SHOP_ADDRESS GET /orders?page=1"), calls.made)
                assertEquals(listOf("$SHOP_ADDRESS GET /orders?page=2"), calls.unmade)
            }
            val failed =
                assertFailsWith<AppReplayFailed> {
                    appReplayAs(file) {
                        shop().orders(1).text()
                        assertAllCallsMade()
                    }
                }
            assertEquals(listOf("$SHOP_ADDRESS GET /orders?page=2"), assertIs<AppProblem.CallsNotMade>(failed.problems.single()).calls)
        }

    @Test
    fun aFileOfRealBytesIsRefusedUnlessTheTestSaysSo() =
        runTest {
            val file = recordShop(canned) { it.orders(1).text() }
            assertFailsWith<RealBytesRefused> { replayApp(recordingOf(file), HttpPeer.Default) { } }
        }

    private suspend fun kotlinx.coroutines.test.TestScope.appReplayAs(
        file: com.ditchoom.buffer.PlatformBuffer,
        body: suspend AppReplay.() -> Unit,
    ) = replayApp(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow, body = body)
}
