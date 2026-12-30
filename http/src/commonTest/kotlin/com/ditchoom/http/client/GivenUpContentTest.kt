package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Content that its writer gave up is never finished, whatever the writer does then and whenever the connection hears of the cut. */
@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
class GivenUpContentTest {
    private class Told : ContentOutlet {
        var finishes = 0

        override fun piece(piece: ByteSegments): Put = error("nothing was written")

        override fun finish(trailers: Fields): Put {
            finishes++
            return Put.Taken
        }
    }

    @Test
    fun aFinishAfterFailIsRefusedThoughTheConnectionHasNotHeardOfTheCutYet() =
        runTest {
            // The attempt is on no connection: the cut that [RequestBody.fail] asks for has reached none.
            val content = Outflow(BufferFactory.managed(), VirtualClock(), CallMeter(), TransferTotal.Unknown)
            try {
                content.body.fail(End.PeerFinished)
            } catch (_: ContentFailed) {
                // The writer's block swallows it, and goes on as if its content were whole.
            }
            assertIs<End.WeClosed>(content.body.closeWrite().fold({ null }, { it }))
            val connection = Told()
            content.writeTo(connection) { }
            assertEquals(0, connection.finishes)
        }
}
