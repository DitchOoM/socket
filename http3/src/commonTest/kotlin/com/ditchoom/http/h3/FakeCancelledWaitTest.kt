package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.client.PushedStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlin.test.AfterTest
import kotlin.test.Test

/** The fakes HTTP/3's tests run on, held to what quiche does with a cancelled caller ([CancelledWaitContract]). */
class FakeCancelledWaitTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aCancelledWaitOfAFakeStreamEndsWithItsJobsOwnCancellation() =
        recordedTest {
            val stream = FakeStream(0, PushedStream())
            stream.send.writeGate = CompletableDeferred()
            val filler = FixtureBuffers.allocate(16.bytes)
            repeat(16) { filler.writeByte(0) }
            filler.resetForRead()
            CancelledWaitContract.aStreamsWaits(this, stream, filler)
        }

    @Test
    fun aCancelledWaitOfAFakeConnectionEndsWithItsJobsOwnCancellation() =
        recordedTest {
            val connection = FakeQuicConnection(incoming = flow { awaitCancellation() })
            connection.limitBidiStreamsTo(0)
            CancelledWaitContract.aConnectionsWaits(this, connection)
        }
}
