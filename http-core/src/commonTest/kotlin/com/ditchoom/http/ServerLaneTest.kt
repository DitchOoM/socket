package com.ditchoom.http

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The server lane's interfaces live in http-core, so a server of any HTTP version implements them without `http1`:
 * this file names no HTTP/1.1 type, and compiles only while [RequestEvents] and [ResponseContent] are in `com.ditchoom.http`.
 */
class ServerLaneTest {
    private class Recorder : RequestEvents {
        val log = mutableListOf<String>()

        override fun piece(content: ByteSegments) {
            log += "piece"
        }

        override fun contentEnded(
            end: End,
            trailers: Fields,
        ) {
            log += "contentEnded:$end:${trailers === Fields.Empty}"
        }

        override fun ended(end: End) {
            log += "ended:$end"
        }
    }

    private class Outlet : ContentOutlet {
        val log = mutableListOf<String>()

        override fun piece(piece: ByteSegments): Put {
            log += "piece"
            return Put.Taken
        }

        override fun finish(trailers: Fields): Put {
            log += "finish"
            return Put.Taken
        }
    }

    @Test
    fun requestEventsAreOrderedByTheirImplementer() {
        val events: RequestEvents = Recorder()
        events.contentEnded(End.PeerFinished, Fields.Empty)
        events.ended(End.WeFinished)
        assertEquals(2, (events as Recorder).log.size)
        assertTrue(events.log.first().startsWith("contentEnded:"))
        assertTrue(events.log.last().startsWith("ended:"))
    }

    @Test
    fun responseContentNoneOffersNothing() {
        val out = Outlet()
        ResponseContent.None.writeTo(out)
        assertEquals(emptyList(), out.log)
    }

    @Test
    fun responseContentOffersToTheOutlet() {
        val out = Outlet()
        ResponseContent { it.finish(Fields.Empty) }.writeTo(out)
        assertEquals(listOf("finish"), out.log)
    }
}
