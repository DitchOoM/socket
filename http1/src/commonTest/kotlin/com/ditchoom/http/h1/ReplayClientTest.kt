@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.replaycheck.ReplayRig
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import com.ditchoom.sansio.replaycheck.replayCheck
import com.ditchoom.sansio.replaycheck.startOn
import com.ditchoom.sansio.testkit.EventLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The completeness check over the HTTP/1.1 client machine, with its conformance rows: a request goes in as a call, the
 * response comes in cut in two, and a fresh client fed what the recording kept answers the same, byte for byte, and ends
 * in the same state (every event it reported).
 */
class ReplayClientTest {
    /** One client machine under a session, and the op that makes its request. */
    private class H1Rig(
        private val case: ClientCase,
    ) {
        val log = EventLog()
        lateinit var client: H1Client
        val events = LoggedResponse(log)
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine {
                        client = H1Client(case.settings, testMemory)
                        return LoggedClient(client, log)
                    }

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )

        /** The request of [head] with content [pieces], as an operation that says what it asked. */
        inner class Call(
            private val head: RequestHead,
            private val pieces: List<String>,
            private val upgrade: Boolean,
        ) : Op() {
            override fun run(now: Nanos) {
                val content = if (pieces.isEmpty()) MessageContent.None else ScriptedContent(pieces)
                val _ =
                    if (upgrade) client.upgrade(head, content, events, RecordingMachine(log)) else client.send(head, content, events)
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun save(into: CallBuilder) {
                into.kind(if (upgrade) "h1.upgrade" else "h1.send").text(head.method.token).text(head.target.text)
                into.number(head.fields.size.toLong()).number(pieces.size.toLong()).number(head.version.major * 10L + head.version.minor)
                for (i in 0 until head.fields.size) {
                    val value = head.fields.value(i)
                    into.text(head.fields.name(i).text).text(value.readText(value.remaining()))
                }
                for (piece in pieces) into.text(piece)
            }
        }

        fun call(): Call = Call(case.request, case.content, case.upgrade)

        val rig =
            ReplayRig(session, { _, parts -> again(parts) }) { log.transcript() }

        private fun again(parts: CallParts): Op {
            val fields = parts.number(0).toInt()
            val contents = parts.number(1).toInt()
            val pairs = List(fields) { parts.textOf(2 + 2 * it) to parts.textOf(3 + 2 * it) }
            val version = HttpVersion.of(parts.number(2).toInt() / 10, parts.number(2).toInt() % 10)
            val head = requestHead(Method(parts.textOf(0)), parts.textOf(1), *pairs.toTypedArray(), version = version)
            return Call(head, List(contents) { parts.textOf(2 + 2 * fields + it) }, parts.kind == "h1.upgrade")
        }
    }

    private fun text(s: String): ReadBuffer = wire(s)

    /** Runs [case] as a session on a tape, its response cut at [cut], the peer then finishing; answers the recording. */
    private fun record(
        case: ClientCase,
        cut: Int,
    ): Pair<Recorder<*>, String> {
        val clock = TapeClock()
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
        val rig = H1Rig(case)
        val run = rig.session.startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(ROOM)
        val call = rig.call()
        rig.session.reserve(call, { error("full") }, { error("ended") }) { val _ = rig.session.submit(it) }
        clock.advanceTo(Nanos(10))
        var next = link.flush(ROOM).next
        var over = false
        var refused = false
        val pieces = listOf(case.response.substring(0, cut), case.response.substring(cut)).filter { it.isNotEmpty() }
        for ((n, piece) in pieces.withIndex()) {
            if (over) break
            clock.advanceTo(Nanos(20L + n))
            if (!refused) {
                val want = link.offer(text(piece), Mark.None)
                refused = want.toString().startsWith("Want.stop")
            }
            next = link.flush(ROOM).next
            over = abort(link, next)
        }
        if (!over) {
            clock.advanceTo(Nanos(100))
            if (!refused) {
                val _ = link.offer(ReadBuffer.EMPTY_BUFFER, Mark.Finished)
            }
            next = link.flush(ROOM).next
            over = abort(link, next)
        }
        if (!over) link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        return recorder to rig.log.transcript()
    }

    /** What a pump does with a machine that aborts: ends the link, telling the machine. */
    private fun abort(
        link: Tape.Link,
        next: com.ditchoom.sansio.Next,
    ): Boolean {
        val code = next.fold({ null }, { null }, { null }) { it }
        if (code == null) return false
        link.end(End.WeReset(code))
        return true
    }

    // Four tests, each every fourth row (a browser run gives a test 2 s; all rows took more).
    @Test
    fun everyConformanceRowReplaysTheSameWhole_andCutInTwo0() = conformanceRowsReplay(0)

    @Test
    fun everyConformanceRowReplaysTheSameWhole_andCutInTwo1() = conformanceRowsReplay(1)

    @Test
    fun everyConformanceRowReplaysTheSameWhole_andCutInTwo2() = conformanceRowsReplay(2)

    @Test
    fun everyConformanceRowReplaysTheSameWhole_andCutInTwo3() = conformanceRowsReplay(3)

    private fun conformanceRowsReplay(remainder: Int) {
        val rows = ClientTable().rows.filterIndexed { index, _ -> index % 4 == remainder }
        assertTrue(rows.isNotEmpty())
        var replayed = 0
        for (row in rows) {
            val case = row.case
            for (cut in listOf(case.response.length, case.response.length / 2, 1)) {
                val (recorder, digest) = record(case, cut)
                val report = replayCheck(recorder.recording().all, digest, H1Rig(case).rig)
                assertTrue(report.same, "${row.section} ${row.rule} cut at $cut: $report")
                report.replayed.release()
                recorder.release()
                replayed++
            }
        }
        assertEquals(rows.size * 3, replayed)
    }

    @Test
    fun aRequestWithContentReplaysItsCallFieldsAndPieces() {
        val case =
            ClientCase(
                "content",
                requestHead(Method.Post, "/upload", "host" to "h", "content-length" to "6"),
                "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok",
                content = listOf("abc", "def"),
            )
        val (recorder, digest) = record(case, 20)
        assertTrue(digest.contains("exchange"), digest)
        val report = replayCheck(recorder.recording().all, digest, H1Rig(case).rig)
        assertTrue(report.same, "$report")
        report.replayed.release()
        recorder.release()
    }

    private companion object {
        const val ROOM = 64 * 1024
    }
}
