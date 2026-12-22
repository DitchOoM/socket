package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Calls on the api are recorded, and the same calls played from that tape ask for what the tape holds; a core that asks for something
 * else, for more, or for less is told at the first call that differs, in words. The tape's file and its text dump read back as written,
 * and a tape cut at its cap says so. The calls here are made by hand on a stub: a core's own run (a pair, a connection) is the kept
 * replay's ([TapeKeptReplayTests]), and a run that is abandoned half way leaves its buffers out of the pool.
 */
class TapeRoundTripTests {
    private val before = TapeBook.mode
    private val conn = QuicheConn(7L)

    @AfterTest
    fun back() {
        TapeBook.mode = before
    }

    private fun calls(
        api: QuicheApi,
        stream: Long = 4L,
    ) {
        api.connIsEstablished(conn)
        api.connStreamCapacity(conn, QuicStreamId(stream))
        api.connIsClosed(conn)
    }

    private fun recorded(): TapeData {
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        calls(TapeBook.api(StubQuicheApi()))
        val tape = TapeBook.take().single()
        assertEquals(3, tape.calls)
        return TapeData(linkedMapOf("calls" to tape.calls.toString()), tape.snapshot())
    }

    @Test
    fun theSameCallsPlayedFromTheirTapeAreAskedForAndNothingElse() {
        val player = TapePlayer(recorded())
        TapeBook.mode = TapeMode.Replay(player)
        calls(TapeBook.api(StubQuicheApi()))
        assertNull(player.divergence)
        assertEquals("", player.unplayed())
        assertTrue(player.finished)
    }

    @Test
    fun aCallWithAnotherArgumentIsToldAtThatCallWithBothValues() {
        val player = TapePlayer(recorded())
        TapeBook.mode = TapeMode.Replay(player)
        assertFailsWith<TapeDiverged> { calls(TapeBook.api(StubQuicheApi()), stream = 8L) }
        val difference = assertNotNull(player.divergence)
        assertEquals(2, difference.call)
        assertContains(difference.text, "streamId = 8")
        assertContains(difference.text, "the tape holds 4")
    }

    @Test
    fun aCallThatIsNotTheTapesNextIsToldWithBothNames() {
        val player = TapePlayer(recorded())
        TapeBook.mode = TapeMode.Replay(player)
        val api = TapeBook.api(StubQuicheApi())
        assertFailsWith<TapeDiverged> { api.connIsClosed(conn) }
        val difference = assertNotNull(player.divergence)
        assertEquals(1, difference.call)
        assertContains(difference.text, "connIsClosed")
        assertContains(difference.text, "connIsEstablished")
    }

    @Test
    fun aCoreThatAsksForMoreThanTheTapeHoldsIsToldAtTheFirstCallPastIt() {
        val player = TapePlayer(recorded())
        TapeBook.mode = TapeMode.Replay(player)
        val api = TapeBook.api(StubQuicheApi())
        calls(api)
        assertFailsWith<TapeDiverged> { api.connIsClosed(conn) }
        val difference = assertNotNull(player.divergence)
        assertEquals(3, difference.call)
        assertContains(difference.text, "the tape has no more calls")
    }

    @Test
    fun aCoreThatStopsEarlyIsToldWhichCallItNeverMade() {
        val player = TapePlayer(recorded())
        TapeBook.mode = TapeMode.Replay(player)
        val api = TapeBook.api(StubQuicheApi())
        api.connIsEstablished(conn)
        assertNull(player.divergence)
        assertContains(player.unplayed(), "the tape holds connStreamCapacity next (call 2 of 3)")
    }

    @Test
    fun theAnswersComeFromTheTapeNotFromTheStubThatMadeThem() {
        val stub = StubQuicheApi().also { it.streamCapacity = 777L }
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        val recording = TapeBook.api(stub)
        val capacity = recording.connStreamCapacity(conn, QuicStreamId(4L))
        val data =
            TapeBook.take().single().let { TapeData(linkedMapOf("calls" to it.calls.toString()), it.snapshot()) }
        val player = TapePlayer(data)
        TapeBook.mode = TapeMode.Replay(player)
        val played = TapeBook.api(StubQuicheApi().also { it.streamCapacity = 1L })
        assertEquals(777L, capacity)
        assertEquals(777L, played.connStreamCapacity(conn, QuicStreamId(4L)))
    }

    @Test
    fun theFileReadsBackAsWrittenAndTheDumpNamesTheCalls() {
        val data = recorded()
        val again = TapeData.decode(data.encode())
        assertEquals(data.header, again.header)
        assertTrue(data.words.contentEquals(again.words))
        val dump = TapeDump.render(again)
        assertContains(dump, "#1 t1 connIsEstablished(conn=7)")
        assertContains(dump, "connStreamCapacity(conn=7, streamId=4) -> 1048576")
        assertContains(dump, "connIsClosed(conn=7)")
    }

    @Test
    fun aTapeThatReachedItsCapIsFollowedToTheCutWhichSaysWhatIsLost() {
        TapeBook.mode = TapeMode.Off
        val tape = Tape(TapeBudget(1024))
        repeat(1000) {
            tape.open(TapeOp.connIsClosed)
            tape.arg(7L)
            tape.answer(false)
            tape.close(false)
        }
        assertTrue(tape.cut)
        assertTrue(tape.calls in 1 until 1000)
        assertEquals(1000, tape.calls + tape.lost)
        val data = TapeData.decode(TapeData.of(emptyMap(), listOf(tape)).encode()).tapes().single()
        assertEquals("", data.refusal())
        // Whole records only: reading the kept words ends exactly at their end.
        assertEquals(tape.calls, data.records().size)
        val player = TapePlayer(data)
        repeat(tape.calls) { player.api.connIsClosed(conn) }
        assertFailsWith<TapeDiverged> { player.api.connIsClosed(conn) }
        val end = assertIs<Divergence.Cut>(player.divergence)
        assertEquals(tape.calls, end.call)
        assertContains(end.text, "${tape.lost} later calls were not kept")
    }

    private fun Tape.write(calls: Int) =
        repeat(calls) {
            open(TapeOp.connIsClosed)
            arg(7L)
            answer(false)
            close(false)
        }

    /** The process may keep an api for good (its clock pin does), and with it the tape it writes: a tape of a test that ended holds nothing. */
    @Test
    fun theTapeOfATestThatEndedHoldsNoMemoryAndRecordsNothingMore() {
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        val kept = RecordingQuicheApi(StubQuicheApi())
        val api = TapeBook.api(StubQuicheApi())
        calls(api)
        val tape = (api as RecordingQuicheApi).tape
        assertEquals(3, tape.calls)
        TapeBook.begin()
        assertEquals(0, tape.held)
        calls(api)
        assertEquals(0, tape.held)
        assertEquals(0, tape.size)
        assertTrue(kept.tape.held > 0)
    }

    @Test
    fun tapesThatWriteSideBySideHoldNoMoreThanOneCapTogether() {
        val budget = TapeBudget(256 * 1024)
        val tapes = List(5) { Tape(budget) }
        repeat(100) { tapes.forEach { it.write(100) } }
        assertTrue(tapes.sumOf { it.held } <= 256 * 1024)
        assertTrue(tapes.any { it.cut })
        tapes.forEach { assertEquals(10_000, it.calls + it.lost) }
    }

    @Test
    fun anApiMadeOnceTheCapWasSpentHasATapeCutBeforeItsFirstCall() {
        val whole = Tape(TapeBudget(1024)).also { it.write(3) }
        val none = Tape(TapeBudget(0)).also { it.write(3) }
        assertTrue(none.used)
        val data = TapeData.decode(TapeData.of(emptyMap(), listOf(whole, none)).encode())
        val players = data.tapes().map { TapePlayer(it) }
        repeat(3) { players[0].api.connIsClosed(conn) }
        assertEquals("", players[0].unplayed())
        assertFailsWith<TapeDiverged> { players[1].api.connIsClosed(conn) }
        assertEquals(0, assertIs<Divergence.Cut>(players[1].divergence).call)
    }

    @Test
    fun aTestWithTwoApisKeepsATapeForEachAndAReplayAnswersEachFromItsOwn() {
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        val first = TapeBook.api(StubQuicheApi())
        val second = TapeBook.api(StubQuicheApi())
        second.connIsClosed(conn)
        calls(first, stream = 12L)
        val data = TapeData.decode(TapeData.of(emptyMap(), TapeBook.take()).encode())
        val players = data.tapes().map { TapePlayer(it) }
        TapeBook.mode = TapeMode.Replay(players)
        val again = TapeBook.api(StubQuicheApi())
        val other = TapeBook.api(StubQuicheApi())
        calls(again, stream = 12L)
        other.connIsClosed(conn)
        assertEquals(listOf("", ""), players.map { it.unplayed() })
        assertEquals(listOf(null, null), players.map { it.divergence })
    }

    @Test
    fun aSecondThreadInsideAtOnceMarksTheTapeAndNeverThrowsIntoTheCore() {
        val tape = Tape(TapeBudget(1024))
        tape.open(TapeOp.connIsClosed)
        tape.arg(7L)
        var thrown: Throwable? = null
        val other =
            Thread {
                try {
                    repeat(500) {
                        tape.open(TapeOp.connIsClosed)
                        tape.arg(8L)
                        tape.answer(true)
                        tape.close(false)
                    }
                } catch (e: Throwable) {
                    thrown = e
                }
            }
        other.start()
        other.join()
        tape.answer(false)
        tape.close(false)
        assertNull(thrown)
        assertTrue(tape.overlapped)
        assertContains(TapeData(linkedMapOf("overlapped" to "true"), tape.snapshot()).refusal(), "two threads were inside")
    }

    @Test
    fun whatTheCoreDrewIsSwappedForWhatTheTapeDrewWhereverItAppears() {
        val swap = IdSwap()
        val was = byteArrayOf(1, 2, 3, 4)
        val now = byteArrayOf(9, 8, 7, 6)
        swap.pair(was, now)
        val datagram = byteArrayOf(0, 1, 2, 3, 4, 5, 1, 2, 3, 4)
        assertEquals(listOf<Byte>(0, 9, 8, 7, 6, 5, 9, 8, 7, 6), swap.apply(datagram).toList())
        assertEquals(listOf<Byte>(0, 1, 2), swap.apply(byteArrayOf(0, 1, 2)).toList())
    }
}
