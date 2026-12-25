@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** A caller that gives up on one HTTP/3 call with `withTimeout` resets that call's stream and no other: the connection's other calls go on. */
class Http3CancelOneCallTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aCallThatTimesOutResetsItsOwnStreamAndAnotherCallOnTheConnectionFinishes() =
        recordedTest {
            val silent = PushedStream()
            val answered = PushedStream()
            val connection =
                FakeQuicConnection(
                    ArrayDeque(uniSinks(*clientUniIds)),
                    incoming = listOf(H3Wire.control(3)),
                    bidi = ArrayDeque(listOf(FakeStream(0, silent), FakeStream(4, answered))),
                )
            val http3 = bootstrapClient(this, connection, TransportConfig.Default.leaked())
            val slow =
                async {
                    withTimeout(5.seconds) {
                        http3.request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/slow")))
                    }
                }
            runCurrent()
            val other = async { http3.request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/other"))) }
            runCurrent()
            answered.push(H3Wire.headers(":status" to "200"))
            answered.finish()
            runCurrent()
            assertEquals(
                200,
                other
                    .await()
                    .also { it.close() }
                    .status.code,
                "the other call is answered while the first still waits",
            )

            advanceTimeBy(6.seconds)
            runCurrent()
            assertFailsWith<TimeoutCancellationException> { slow.await() }
            assertEquals(
                Http3ErrorCode.REQUEST_CANCELLED,
                silent.stopCode ?: silent.resetCode,
                "the call that timed out ended its own stream by name (stop=${silent.stopCode} reset=${silent.resetCode})",
            )
            assertNull(answered.resetCode, "the finished call's stream was not reset")
            assertNull(connection.closeErrorCode.takeIf { it.isCompleted }, "one call's timeout does not end the connection")
        }
}
