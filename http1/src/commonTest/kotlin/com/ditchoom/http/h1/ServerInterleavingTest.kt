package com.ditchoom.http.h1

import com.ditchoom.http.ResponseContent
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.EventLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pipelining and close races, forced: every order of the events that can race on one connection is run, and each must
 * keep the same promises. The machine is confined to its lane (no shared state, so nothing for Lincheck to model); the
 * races are between what the peer sends, what the handler answers and when, and who closes, which these orders cover.
 */
class ServerInterleavingTest {
    private val first = "GET /0 HTTP/1.1\r\nHost: h\r\n\r\n"
    private val second = "POST /1 HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\nabc"
    private val third = "GET /2 HTTP/1.1\r\nHost: h\r\n\r\n"

    private enum class Step { FeedSecond, FeedThird, Answer0, Answer1, Answer2, Close, PeerFinish, NoRoom, Room }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) {
            listOf(items)
        } else {
            items.indices.flatMap { i -> permutations(items - items[i]).map { listOf(items[i]) + it } }
        }

    /**
     * Runs [order] after the first request arrived: each step, then a flush. Answers per exchange: body = its index.
     * Checks the promises and answers what was written as text.
     */
    private fun run(order: List<Step>): String {
        val rig = ServerRig()
        val h = rig.h
        val server = rig.server
        val written = StringBuilder()
        var finished = false
        h.feed(first)
        for (step in order) {
            if (h.isEnded) break
            when (step) {
                Step.FeedSecond -> if (!finished && !h.hasRefused) h.feed(second)
                Step.FeedThird -> if (!finished && !h.hasRefused) h.feed(third)
                Step.Answer0, Step.Answer1, Step.Answer2 -> {
                    val i = step.ordinal - Step.Answer0.ordinal
                    if (i < rig.requests.exchanges.size) {
                        val x = rig.requests.exchanges[i]
                        val answered = server.respond(x, responseHead(Status.Ok, "Content-Length" to "1"), ScriptedContent(listOf("$i")))
                        assertTrue(answered == Answered.Taken || answered == Answered.Closed, "$order: $answered")
                    }
                }
                Step.Close -> server.close()
                Step.PeerFinish ->
                    if (!finished) {
                        finished = true
                        h.finish()
                    }
                Step.NoRoom -> h.room(0)
                Step.Room -> h.room(Int.MAX_VALUE)
            }
            h.flush()
            written.append(hexToText(h.writtenHex()))
        }
        h.room(Int.MAX_VALUE)
        // Answer whatever is still unanswered so every order can drain.
        for ((i, x) in rig.requests.exchanges.withIndex()) {
            if (h.isEnded) break
            try {
                server.respond(x, responseHead(Status.Ok, "Content-Length" to "1"), ScriptedContent(listOf("$i")))
            } catch (_: AlreadyAnswered) {
            }
        }
        h.flush()
        written.append(hexToText(h.writtenHex()))
        if (!h.isEnded && !finished && !h.hasRefused) h.finish()
        if (!h.isEnded) h.lose()
        h.assertNothingKept()

        // Promises: answers go out in request order, each at most once; every exchange read ends exactly once, after its
        // content ended; the link ends once.
        val bodies = Regex("content-length: 1\r\n(?:connection: close\r\n)?\r\n(\\d)").findAll(written).map { it.groupValues[1] }.toList()
        assertEquals(bodies.sorted(), bodies, "$order: answers out of order: $written")
        assertEquals(bodies.distinct(), bodies, "$order: an answer written twice: $written")
        assertEquals(bodies, bodies.indices.map { "$it" }, "$order: an answer skipped: $written")
        val read = rig.requests.exchanges.size
        assertEquals(read, rig.requests.ends.size, "$order: exchanges read $read, ended ${rig.requests.ends.size}\n${rig.log.transcript()}")
        assertEquals(read, rig.requests.contentEnds, "$order: content ends\n${rig.log.transcript()}")
        assertEquals(1, rig.log.endCount, "$order: link ends")
        val finishes = Regex("\\|Finished\\|").findAll(written).count()
        assertTrue(finishes <= 1, "$order: finished $finishes times")
        assertTrue(!written.contains("|Finished|") || written.endsWith("|Finished|"), "$order: bytes after our finish: $written")
        return written.toString()
    }

    @Test
    fun pipelinedAnswersInEveryOrderGoOutInRequestOrder() {
        val orders = permutations(listOf(Step.FeedSecond, Step.FeedThird, Step.Answer0, Step.Answer1, Step.Answer2))
        for (order in orders) {
            val out = run(order)
            assertTrue(out.contains("\r\n\r\n0"), "$order: $out")
        }
    }

    @Test
    fun closeRacingAnswersAndArrivalsNeverLosesAnAnswerToARequestRead() {
        for (order in permutations(listOf(Step.FeedSecond, Step.Answer0, Step.Answer1, Step.Close, Step.PeerFinish))) run(order)
    }

    @Test
    fun aStarvedOutletRacingAnswersAndTheCloseKeepsTheOrder() {
        for (order in permutations(listOf(Step.NoRoom, Step.FeedSecond, Step.Answer1, Step.Answer0, Step.Close, Step.Room))) run(order)
    }

    // ── bytes left unread while a switch is decided: re-offered (Next.Reoffer) once it is ───────────────────────────

    @Test
    fun earlyTunnelBytesReachTheMachineAboveWhenTheSwitchIsAnswered() {
        val log = EventLog()
        val rig = ServerRig()
        rig.h.feed("CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\n\r\nclienthello")
        rig.server.switchTo(rig.requests.exchanges[0], responseHead(Status.Ok), RecordingMachine(log))
        rig.h.flush()
        assertTrue(log.transcript().contains("636c69656e7468656c6c6f"), "no new byte arrived, yet the early ones must: ${log.transcript()}")
    }

    @Test
    fun aRequestPipelinedAfterADeclinedUpgradeIsReadWhenTheUpgradeIsAnswered() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\nUpgrade: h2c\r\n\r\nGET /next HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok, "Content-Length" to "0"), ResponseContent.None)
        rig.h.flush()
        assertEquals(2, rig.requests.exchanges.size, "the pipelined request must be read without another byte arriving")
    }

    @Test
    fun bytesAndThePeersFinishBeforeTheSwitchReachTheMachineAboveInOrder() {
        // Each offer as it reached the machine above: its bytes, then its mark (which ends them).
        val offers = mutableListOf<String>()
        val above =
            object : Machine {
                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    val b = input.bytes
                    offers += buildString { while (b.hasRemaining()) append(b.readByte().toInt().toChar()) } + "|$mark"
                    return Want.More
                }

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next = Next.Idle

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = Unit
            }
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\nUpgrade: websocket\r\n\r\nlast")
        rig.h.finish()
        rig.server.switchTo(rig.requests.exchanges[0], responseHead(Status.SwitchingProtocols), above)
        rig.h.flush()
        assertEquals(listOf("last|Mark.Finished"), offers, "bytes, then the finish")
    }

    @Test
    fun theWholeConnectionEndsOnceWhateverTheOrder() {
        // A smaller check over the end: the verdict is typed and reported once, also when the link is lost mid-answer.
        val rig = ServerRig()
        rig.h.feed(first + second)
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok), ScriptedContent(listOf("a", "b")))
        rig.h.room(3)
        rig.h.lose()
        assertEquals(1, rig.log.endCount)
        assertTrue(rig.requests.ends.all { it is End.Lost }, rig.requests.ends.toString())
    }
}
