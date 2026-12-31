@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.IgnoredInput
import com.ditchoom.http.h3.StreamsGivenUp
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** A session ended for ignored input is one of the streams a connection may give up ([StreamsGivenUp]). */
class WebTransportSessionsGivenUpTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aSessionEndedForIgnoredInputCountsForItsConnection() =
        recordedTest {
            val config =
                TransportConfig.Default
                    .leaked()
                    .withClocks(testScheduler.virtualClocks())
                    .withWorkers(StandardTestDispatcher(testScheduler))
            val rig = serverRig(config, limit = WebTransportSessionLimit(2u))
            repeat(StreamsGivenUp.AT_ONCE - 1) {
                rig.sessions.link.givenUp
                    .count()
            }
            val ignored = List(64) { dataFrame(capsule(0x21, List(1000) { 0x47 })) }.flatten()
            for (id in listOf(0L, 4L)) {
                assertFalse(rig.connection.closeErrorCode.isCompleted, "the connection closed before session $id")
                val session = open(rig.admitted(id))
                repeat(IgnoredInput.MOST / ignored.size + 1) { session.connect.send(ignored) }
                runCurrent()
                assertIs<Http3Violation.Abuse.NothingButIgnored>(session.end.await().end)
            }
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, rig.connection.closeErrorCode.await())
            rig.end()
        }
}
