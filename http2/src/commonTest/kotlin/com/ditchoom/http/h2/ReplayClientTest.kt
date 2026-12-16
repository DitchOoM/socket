@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Describes
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The completeness check over the HTTP/2 client machine and its conformance rows: after the server's preface a request is
 * made as a call, the row's bytes arrive cut in two, and a fresh client fed what the recording kept answers the same, byte
 * for byte (frames, HPACK state and all), and ends in the same state.
 */
class ReplayClientTest {
    /** One client machine under a session, and the op that makes its request. */
    private class H2Rig {
        val log = ArrayList<String>()
        lateinit var client: H2Client
        val events = Recorded(log, "s")
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.managed()).also { client = it }

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )

        inner class Call(
            private val head: RequestHead,
        ) : Op(),
            Describes {
            override fun run(now: Nanos) {
                val _ = client.send(head, RequestContent.None, events)
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun describe(into: CallBuilder) {
                into
                    .kind("h2.send")
                    .text(head.method.token)
                    .text(head.target.text)
                    .number(head.fields.size.toLong())
                for (i in 0 until head.fields.size) {
                    val value = head.fields.value(i)
                    into.text(head.fields.name(i).text).text(value.readText(value.remaining()))
                }
            }
        }

        /** What the client and its exchange left behind: every event, the exchange's end and the connection's verdict. */
        fun digest(): String = log.joinToString("|") + " verdict=" + client.verdict(End.WeFinished)

        val rig = ReplayRig(session, { _, parts -> again(parts) }) { digest() }

        private fun again(parts: CallParts): Op {
            val n = parts.number(0).toInt()
            val pairs = List(n) { parts.textOf(2 + 2 * it) to parts.textOf(3 + 2 * it) }
            return Call(request(Method(parts.textOf(0)), parts.textOf(1), *pairs.toTypedArray()))
        }
    }

    private fun record(
        row: Row,
        cut: Int,
    ): Pair<Recorder<*>, String> {
        val clock = TapeClock()
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
        val rig = H2Rig()
        val run = rig.session.startOn(tape)
        val link = tape.dial()
        link.open()
        var over = abort(link, link.flush(ROOM).next)
        var refused = false

        fun deliver(
            bytes: ByteArray,
            at: Long,
        ) {
            if (over || bytes.isEmpty()) return
            clock.advanceTo(Nanos(at))
            if (!refused) refused = link.offer(buffer(bytes), Mark.None).toString().startsWith("Want.stop")
            over = abort(link, link.flush(ROOM).next)
        }
        deliver(row.hello, 5)
        if (!over) {
            clock.advanceTo(Nanos(10))
            rig.session.reserve(
                rig.Call(request(row.method, "/", "host" to "h")),
                { error("full") },
                { error("ended") },
            ) { val _ = rig.session.submit(it) }
            over = abort(link, link.flush(ROOM).next)
        }
        val half = minOf(cut, row.bytes.size)
        deliver(row.bytes.copyOfRange(0, half), 20)
        deliver(row.bytes.copyOfRange(half, row.bytes.size), 21)
        deliver(frame(PING, 0, 0, ByteArray(8) { 0x70 }), 30)
        if (!over) link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        return recorder to rig.digest()
    }

    private fun abort(
        link: Tape.Link,
        next: Next,
    ): Boolean {
        val code = next.fold({ null }, { null }, { null }) { it }
        if (code == null) return false
        link.end(End.WeReset(code))
        return true
    }

    @Test
    fun conformanceRowsReplayTheSame_cutInTwo() {
        // Every EVERY-th row (the rows run in a fixed order, so the same ones each run): a client machine is heavy to make (its
        // HPACK tables and arena), and a test on Node has two seconds. The rows are the connection errors, the stream resets
        // and the carried-on ones alike, so each kind of verdict is replayed.
        val rows = ConformanceTest().rows
        assertTrue(rows.size > 50, "${rows.size} rows")
        var replayed = 0
        val kinds = HashSet<String>()
        for ((n, row) in rows.withIndex()) {
            if (n % EVERY != 0) continue
            val (recorder, digest) = record(row, row.bytes.size / 2)
            val report = replayCheck(recorder.recording().all, digest, H2Rig().rig)
            assertTrue(report.same, "${row.label}: $report")
            report.replayed.release()
            recorder.release()
            kinds.add(row.outcome::class.simpleName.orEmpty())
            replayed++
        }
        assertEquals((rows.size + EVERY - 1) / EVERY, replayed)
        assertTrue(kinds.size >= 2, "$kinds")
    }

    private companion object {
        const val ROOM = 1 shl 20
        const val EVERY = 8
    }
}
