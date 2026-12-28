package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.quiche.core.conn.LeftUnread
import com.ditchoom.quic.quiche.core.demux.LineRoom
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AcceptLineTests {
    private val line = AcceptLine<String>(three, 100.bytes)

    private fun offer(
        name: String,
        ticket: LineTicket<String> = line.ticket(),
    ): LineOffer = line.offer(ticket, name)

    private fun leaves(ticket: LineTicket<String>): Settled = line.ends(ticket, LeftUnread.Nothing)

    private fun ends(
        ticket: LineTicket<String>,
        bytes: Long,
    ): Settled = line.ends(ticket, LeftUnread.Held(bytes))

    private suspend fun next(): String = line.next({ it }, { OVER })

    private fun rest(): List<String> = ArrayList<String>().also { line.drain(it::add) }

    @Test
    fun itKeepsAsManyAsItsLengthAndNoMore() {
        repeat(3) { assertEquals(LineOffer.Kept, offer("$it")) }
        assertEquals(LineRoom.Full, line.now())
        assertEquals(LineOffer.Full, offer("one too many"))
        assertEquals(listOf("0", "1", "2"), rest())
        assertEquals(LineRoom.Free, line.now())
        assertEquals(LineOffer.Kept, offer("after"))
    }

    @Test
    fun oneThatLeavesMakesRoomAndIsNeverTaken() {
        val leaver = line.ticket()
        offer("first")
        offer("leaver", leaver)
        offer("third")
        assertEquals(Settled.Left, leaves(leaver))
        assertEquals(LineRoom.Free, line.now())
        assertEquals(listOf("first", "third"), rest())
        assertEquals(0, line.waiting)
    }

    /** Whoever comes and ends while nobody accepts leaves nothing behind: neither itself nor its place. */
    @Test
    fun placesAreNoMoreThanTheMostThatWaitedAtOnce() {
        offer("stays")
        repeat(1_000) {
            val ticket = line.ticket()
            assertEquals(LineOffer.Kept, offer("$it", ticket))
            assertEquals(Settled.Left, leaves(ticket))
        }
        assertEquals(2L, line.depth)
        assertEquals(listOf("stays"), rest())
        assertEquals(0L, line.depth)
    }

    /** An accept that finds a connection every time has other work of its thread run in between. */
    @Test
    fun aServerThatAcceptsManyInARowGivesOtherWorkItsTurn() =
        recordedTest {
            val long = AcceptLine<String>(many, 100.bytes)
            repeat(MANY) { assertEquals(LineOffer.Kept, long.offer(long.ticket(), "$it")) }
            var accepted = 0
            var atTheirTurn = 0
            launch { atTheirTurn = accepted }
            repeat(MANY) { assertEquals("${accepted++}", long.next({ it }, { OVER })) }
            assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn were accepted before other work had its turn")
        }

    @Test
    fun oneThatWasTakenHasNothingToLeave() =
        recordedTest {
            val ticket = line.ticket()
            offer("taken", ticket)
            assertEquals("taken", next())
            assertEquals(Settled.NotHere, leaves(ticket))
            assertEquals(0, line.waiting)
        }

    @Test
    fun oneThatEndedBeforeItsOfferIsNotKept() {
        val ticket = line.ticket()
        assertEquals(Settled.NotHere, leaves(ticket))
        assertEquals(LineOffer.Ended, offer("late", ticket))
        assertEquals(0, line.waiting)
        assertEquals(emptyList(), rest())
    }

    @Test
    fun oneThatEndsWithSomethingToReadKeepsItsPlaceAndItsTurn() =
        recordedTest {
            val ended = line.ticket()
            offer("ended", ended)
            offer("open")
            assertEquals(Settled.Stays, ends(ended, 40L))
            assertEquals(2, line.waiting)
            assertEquals(40L, line.heldByEnded)
            assertEquals("ended", next())
            assertEquals(0L, line.heldByEnded)
            assertEquals(listOf("open"), rest())
        }

    @Test
    fun oneThatEndedWithSomethingToReadBeforeItsOfferIsKept() {
        val ticket = line.ticket()
        assertEquals(Settled.NotHere, ends(ticket, 40L))
        assertEquals(0L, line.heldByEnded, "nothing is held in a line it is not in")
        assertEquals(LineOffer.Kept, offer("late", ticket))
        assertEquals(40L, line.heldByEnded)
        assertEquals(listOf("late"), rest())
        assertEquals(0L, line.heldByEnded)
    }

    /** The one that reaches the bound stays whole; after it nobody new comes in, and nobody else that ends stays, until an accept makes room. */
    @Test
    fun theEndedOnesHoldNoMoreThanTheirRoomAndWhatTheLastOfThemHad() =
        recordedTest {
            val tickets = List(3) { line.ticket() }
            offer("0", tickets[0])
            offer("1", tickets[1])
            assertEquals(Settled.Stays, ends(tickets[0], 99L))
            assertEquals(LineRoom.Free, line.now())
            assertEquals(Settled.Stays, ends(tickets[1], 1_000L))
            assertEquals(LineRoom.Full, line.now())
            offer("2", tickets[2])
            assertEquals(Settled.Crowded, ends(tickets[2], 1L))
            assertEquals(1_099L, line.heldByEnded)
            val early = line.ticket()
            ends(early, 1L)
            assertEquals(LineOffer.Crowded, offer("early", early))
            assertEquals("0", next())
            assertEquals(LineRoom.Full, line.now())
            assertEquals("1", next())
            assertEquals(LineRoom.Free, line.now())
            assertEquals(0, line.waiting)
        }

    /** What arrives for the open ones counts for who comes next, from the offer until an accept or the end. */
    @Test
    fun whatArrivesForThoseThatWaitKeepsNewOnesOutAndCutsNobody() =
        recordedTest {
            val ticket = line.ticket()
            ticket.arrivals.arrived(1_000)
            assertEquals(LineRoom.Free, line.now(), "it was not offered yet")
            ticket.arrivals.begins()
            offer("open", ticket)
            ticket.arrivals.arrived(60)
            val ended = line.ticket()
            offer("ended", ended)
            assertEquals(Settled.Stays, ends(ended, 39L))
            assertEquals(LineRoom.Free, line.now())
            ticket.arrivals.arrived(1)
            assertEquals(LineRoom.Full, line.now())
            assertEquals(2, line.waiting)
            assertEquals("open", next())
            assertEquals(0L, line.arrivedForOpen)
            assertEquals(LineRoom.Free, line.now())
            ticket.arrivals.arrived(1_000)
            assertEquals(0L, line.arrivedForOpen, "an accepted one is not counted")
        }

    @Test
    fun oneThatEndsIsCountedWithWhatItHoldsAndNoLongerWithWhatArrived() {
        val ticket = line.ticket()
        ticket.arrivals.begins()
        offer("open", ticket)
        ticket.arrivals.arrived(1_000)
        assertEquals(Settled.Stays, ends(ticket, 7L))
        assertEquals(0L, line.arrivedForOpen)
        assertEquals(7L, line.heldByEnded)
    }

    @Test
    fun oneThatWasTakenHoldsNothingInTheLineWhenItEnds() =
        recordedTest {
            val ticket = line.ticket()
            offer("taken", ticket)
            next()
            assertEquals(Settled.NotHere, ends(ticket, 40L))
            assertEquals(0L, line.heldByEnded)
        }

    @Test
    fun aClosedLineGivesWhatWaitsAndTakesNothingMore() =
        recordedTest {
            val leaver = line.ticket()
            offer("leaver", leaver)
            offer("waits")
            leaves(leaver)
            line.close()
            assertEquals(LineOffer.Closed, offer("late"))
            assertEquals("waits", next())
            assertEquals(OVER, next())
            assertEquals(0, line.waiting)
        }

    private companion object {
        const val OVER = "over"
        const val MANY = 1_000
        val many = assertIs<AcceptQueueLength.Made.Ok>(AcceptQueueLength.of(MANY)).length
        val three = assertIs<AcceptQueueLength.Made.Ok>(AcceptQueueLength.of(3)).length
    }
}
