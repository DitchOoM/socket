@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.http.HttpUnfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** What a connection's place keeps of its first end, each order forced: a later end repeats it and claims nothing, the owner counts the connection once. */
class OwnerPlaceTest {
    private val missing = shutdownReportOf(HttpUnfinished(LinkNames.next("place"), UnfinishedWhy.Immediate, emptyList()))

    @Test
    fun aLaterEndTellsTheFirstOnesReportNotConfirmed() {
        val place = OwnerPlace()
        val handed = handedOver()
        assertSame(handed, place.over { handed })
        assertSame(handed, place.over { ShutdownReport.Clean.Confirmed }, "the second end adds nothing and claims nothing")
        assertSame(handed, place.over { missing })
    }

    @Test
    fun anAppCloseThatWinsWhileTheOwnerHasTakenTheConnectionIsKeptForTheOwnersEnd() {
        val place = OwnerPlace()
        val heard = ArrayList<ShutdownReport>()
        place.held {
            heard.add(it)
            // The owner took the connection first: it does not hear this one, it asks for its own end.
            false
        }
        assertSame(missing, place.over { missing }, "the app's close")
        assertEquals(listOf(missing), heard, "it was offered to the owner once, and refused")
        assertSame(
            missing,
            place.over {
                ShutdownReport.Clean.Confirmed
            },
            "the owner's end asks now: it gets the report that was the first, not Confirmed",
        )
        assertEquals(1, heard.size, "offered once, never counted again")
    }

    @Test
    fun aConnectionThatLeftItsOwnerBeforeTheOwnerEndedIsCountedOnlyByTheLeave() {
        val place = OwnerPlace()
        val heard = ArrayList<ShutdownReport>()
        place.held {
            heard.add(it)
            true
        }
        assertSame(missing, place.over { missing })
        assertSame(missing, place.over { ShutdownReport.Clean.Confirmed })
        assertEquals(listOf(missing), heard, "the owner heard it once")
    }

    @Test
    fun aConnectionThatEndedByItselfBeforeItsOwnerTookItIsKeptUntilTheOwnerAsks() {
        val place = OwnerPlace()
        place.overAlone { missing }
        assertSame(missing, place.over { ShutdownReport.Clean.Confirmed })
    }

    @Test
    fun aPlaceThatComesAfterTheEndIsGivenBackOnceWithTheFirstReport() {
        val place = OwnerPlace()
        assertSame(missing, place.over { missing })
        val heard = ArrayList<ShutdownReport>()
        place.held {
            heard.add(it)
            true
        }
        assertEquals(listOf(missing), heard, "a connection that is over leaves its place at once, with the first report")
        assertEquals(false, place.isHeld())
        assertSame(missing, place.over { ShutdownReport.Clean.Confirmed })
        assertEquals(1, heard.size, "and counts once")
    }
}
