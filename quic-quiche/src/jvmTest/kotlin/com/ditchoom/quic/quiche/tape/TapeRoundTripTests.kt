package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A pair run records a tape, and the same run played from that tape asks for what the tape holds; a run that asks for something else is
 * told at the first call that differs, in words. The tape's file and its text dump read back as written, and a tape cut at its cap says so.
 */
class TapeRoundTripTests {
    private val before = TapeBook.mode

    @AfterTest
    fun back() {
        TapeBook.mode = before
    }

    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private fun run(
        quiet: Long,
        loseFirstFromClient: Boolean = false,
    ) = VirtualPair.with(options) { pair ->
        if (loseFirstFromClient) pair.lose(End.Client, 1)
        pair.runFor(quiet.milliseconds)
    }

    private fun recorded(quiet: Long): TapeData {
        TapeBook.mode = TapeMode.Record
        TapeBook.begin()
        run(quiet)
        val tape = TapeBook.take().single()
        assertTrue(tape.calls > 100, "a pair that handshook made ${tape.calls} calls")
        assertTrue(!tape.cut && !tape.overlapped)
        return TapeData(linkedMapOf("calls" to tape.calls.toString()), tape.snapshot())
    }

    @Test
    fun aRunPlayedFromItsOwnTapeAsksForEveryCallOnTheTapeAndNothingElse() {
        val data = recorded(quiet = 200)
        val player = TapePlayer(data)
        TapeBook.mode = TapeMode.Replay(player)
        run(quiet = 200)
        assertNull(player.divergence?.text, "the replay left the tape")
        assertEquals("", player.unplayed())
        assertTrue(player.finished)
    }

    @Test
    fun aRunThatAsksForMoreThanTheTapeHoldsIsToldAtTheFirstCallPastIt() {
        val data = recorded(quiet = 200)
        val player = TapePlayer(data)
        TapeBook.mode = TapeMode.Replay(player)
        assertFailsWith<Throwable> { run(quiet = 5_000) }
        val difference = assertNotNull(player.divergence)
        assertTrue(difference.call > 0)
        assertContains(difference.text, "the tape")
    }

    @Test
    fun aRunThatDoesLessThanTheTapeIsToldWhichCallItNeverMade() {
        val data = recorded(quiet = 2_000)
        val player = TapePlayer(data)
        TapeBook.mode = TapeMode.Replay(player)
        run(quiet = 20)
        assertNull(player.divergence, "the shorter run asked for what the tape holds, as far as it went")
        val rest = player.unplayed()
        assertTrue(rest.isNotEmpty(), "the tape holds calls the shorter run never made")
        assertContains(rest, "the tape holds")
    }

    @Test
    fun aRunWithAFirstDatagramLostAsksForSomethingElseAndTheCallIsNamed() {
        val data = recorded(quiet = 300)
        val player = TapePlayer(data)
        TapeBook.mode = TapeMode.Replay(player)
        assertFailsWith<Throwable> { run(quiet = 300, loseFirstFromClient = true) }
        assertNotNull(player.divergence)
    }

    @Test
    fun theFileReadsBackAsWrittenAndTheDumpNamesTheCalls() {
        val data = recorded(quiet = 100)
        val again = TapeData.decode(data.encode())
        assertEquals(data.header, again.header)
        assertTrue(data.words.contentEquals(again.words))
        val dump = TapeDump.render(again)
        assertContains(dump, "connSend(")
        assertContains(dump, "connRecv(")
        assertContains(dump, "clock.now()")
        assertContains(dump, "io.send(")
    }

    @Test
    fun aTapeThatReachedItsCapIsCutAndRefusedByName() {
        TapeBook.mode = TapeMode.Off
        val tape = Tape(capBytes = 1024)
        repeat(1000) {
            tape.open(TapeOp.connIsClosed)
            tape.arg(7L)
            tape.answer(false)
            tape.close(false)
        }
        assertTrue(tape.cut)
        assertTrue(tape.calls in 1 until 1000)
        val header = linkedMapOf("cut" to tape.cut.toString(), "capBytes" to "1024")
        val refusal = TapeData(header, tape.snapshot()).refusal()
        assertContains(refusal, "cut at 1024 bytes")
        // Whole records only: reading the kept words ends exactly at their end.
        assertEquals(tape.calls, TapeData(header, tape.snapshot()).records().size)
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
