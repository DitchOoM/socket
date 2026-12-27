@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A server that never takes the connection: the silence limit does not run in a dial, so [ConnectLimit] alone ends it, whichever version was to run. */
class DialLimitTest {
    private fun ends(
        url: String,
        silence: Silence,
        limit: ConnectLimit,
        after: Int,
    ) = runTest {
        val net = FakeNetwork(this)
        net.host("dark.test") { }.let { }
        net.noAnswer("dark.test")
        connectionScope(net.config()) {
            val http = httpClientOn(HttpSettings.Default.withConnect(limit).withSilence(silence), Reach.Through(net))
            val calls = LinkedHashSet<CallProgress>()
            val call =
                async {
                    http.send(
                        HttpRequest.of(Method.Get, url),
                        Bodies.Text,
                        CallTracking.Default.onState {
                            call,
                            _,
                            ->
                            calls.add(call).let { }
                        },
                    )
                }
            advanceTimeBy((after - 1).seconds)
            runCurrent()
            assertFalse(call.isCompleted)
            assertSame(CallState.InFlight.Connecting.Dialling, calls.single().state)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertTrue(call.isCompleted, "after $after s")
            assertIs<HttpResult.NotSent>(call.await())
            assertIs<CallState.Ended.Failed>(calls.single().state)
            assertEquals(after.seconds, calls.single().elapsed)
        }
    }

    @Test
    fun aPlainDialEndsAtTenSeconds() = ends("http://dark.test/x", Silence.Default, ConnectLimit.Default, 10)

    @Test
    fun soDoesOneWhoseServerPicksTheVersion() = ends("https://dark.test/x", Silence.Default, ConnectLimit.Default, 10)

    @Test
    fun alsoWithNoSilenceLimit() = ends("http://dark.test/x", Silence.Off, ConnectLimit.Default, 10)

    @Test
    fun aLongerLimitOfItsOwnHolds() = ends("https://dark.test/x", Silence.Default, ConnectLimit.After.of(25.seconds), 25)
}
