@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.RecordsRealBytes::class,
    com.ditchoom.transport.InternalSocketApi::class,
    EngineApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.MonotonicClock
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.BytesSent
import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ConformanceCase
import com.ditchoom.sansio.ConformanceEnds
import com.ditchoom.sansio.ConformanceTool
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Licence
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.Provenance
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.recordConformance
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import java.io.File
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A capture of the real h2spec against [H2TestServer]: each case of the server run is made by its own `h2spec <spec>` process, so the
 * connections the server saw while it ran are that case's (a whole run opens a few more connections than it has cases, and nothing
 * in the bytes says which case a connection belongs to). The server's sessions keep what their machines were offered and what they
 * wrote; each case becomes one `socket-recording v6` SYNTHETIC file of events of layer `h2`: `in` (the client's bytes of one read),
 * `out` (the header of a frame the server wrote) and `end` (the client closed its side), every one at time zero, so the same
 * behaviour is the same bytes on any machine and any run.
 *
 * The capture is the fresh fixture set: [H2SpecRealTest] compares it with the committed fixtures, and the update test writes it.
 */
internal class H2SpecCapture(
    private val bin: String,
) {
    /** One case as the tool ran it: the fixture file [file] (give its memory back with `freeNativeMemory()`) and the tool's own verdict. */
    class CaseRun(
        val id: CaseId.H2Spec,
        val verdict: CaptureVerdict,
        val connections: Int,
        val file: PlatformBuffer,
    )

    fun run(ids: List<CaseId.H2Spec>): List<CaseRun> {
        val recorder = Recorder(128.MiB, WhenFull.Stop)
        val memory = BufferFactory.managed()
        val out = ArrayList<CaseRun>()
        H2TestServer(replaying = Replaying.of(recorder, MonotonicClock, memory, SentBytes.Keep)).use { server ->
            val seen = HashSet<String>()
            for (id in ids) {
                val verdict = runCase(server.port, id)
                // The server sees the client's close a moment after the process is gone.
                waitQuiet(recorder)
                val sessions = ArrayList<String>()
                val facts = LinkedHashMap<String, MutableList<ReplayFact>>()
                for (r in recorder.recording().all) {
                    val f = r.fact as? ReplayFact ?: continue
                    if (f.at.name in seen) continue
                    if (f.at.name !in facts) sessions += f.at.name
                    facts.getOrPut(f.at.name) { ArrayList() } += f
                }
                seen += sessions
                out += CaseRun(id, verdict, sessions.size, fixture(id, verdict, sessions.map { facts.getValue(it) }, memory))
            }
        }
        recorder.release()
        return out
    }

    private fun waitQuiet(recorder: Recorder<*>) {
        var last = -1
        var quiet = 0
        while (quiet < 3) {
            Thread.sleep(40)
            val now = recorder.recording().all.size
            if (now == last) quiet++ else quiet = 0
            last = now
        }
    }

    private fun runCase(
        port: Int,
        id: CaseId.H2Spec,
    ): CaptureVerdict {
        val report = File.createTempFile("h2spec-case", ".xml")
        val log = File.createTempFile("h2spec-case", ".log")
        try {
            val spec = "${id.group.name.lowercase()}/${id.section}/${id.number}"
            val command = listOf(bin, "-h", "127.0.0.1", "-p", port.toString(), "-o", "5", "-j", report.path, "--strict", spec)
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
            check(process.waitFor(2, TimeUnit.MINUTES)) { "h2spec $spec did not finish" }
            check(report.length() > 0) { "h2spec $spec wrote no report (log ${log.path})" }
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report)
            val cases = doc.getElementsByTagName("testcase")
            check(cases.length == 1) { "h2spec $spec ran ${cases.length} cases" }
            val node = cases.item(0) as org.w3c.dom.Element
            val failed = node.getElementsByTagName("error").length + node.getElementsByTagName("failure").length > 0
            return if (failed) CaptureVerdict.Failed else CaptureVerdict.Passed
        } finally {
            report.delete()
            log.delete()
        }
    }

    /** What the capture keeps of one connection, in order: the client's bytes of a read, the header of a frame the server wrote, the client's FIN. */
    sealed interface Piece {
        class In(
            val bytes: ByteArray,
        ) : Piece

        class Out(
            val header: ByteArray,
        ) : Piece

        data object End : Piece
    }

    private fun fixture(
        id: CaseId.H2Spec,
        verdict: CaptureVerdict,
        sessions: List<List<ReplayFact>>,
        memory: BufferFactory,
    ): PlatformBuffer {
        val connections = ArrayList<List<Piece>>()
        for (session in sessions) {
            val pieces = ArrayList<Piece>()
            var pending = ByteArray(0)
            for (f in session) {
                when (f) {
                    is Arrived -> {
                        if (f.size > 0) {
                            val b = copyOf(f.size) { f.writeTo(it) }
                            pieces += Piece.In(ByteArray(f.size) { b[it] })
                        }
                        if (f.mark == Mark.Finished) pieces += Piece.End
                    }
                    is BytesSent -> {
                        if (f.size == 0) continue
                        val bytes = copyOf(f.size) { f.writeTo(it) }
                        pending += ByteArray(f.size) { bytes[it] }
                        while (pending.size >= 9) {
                            val n =
                                ((pending[0].toInt() and 0xFF) shl 16) or ((pending[1].toInt() and 0xFF) shl 8) or
                                    (pending[2].toInt() and 0xFF)
                            if (pending.size < 9 + n) break
                            pieces += Piece.Out(pending.copyOfRange(0, 9))
                            pending = pending.copyOfRange(9 + n, pending.size)
                        }
                    }
                    else -> Unit
                }
            }
            connections += pieces
        }
        return build(id, verdict, connections, memory)
    }

    companion object {
        /** Every case of h2spec's server run, in its order: generic, http2, hpack. */
        val pinned: List<CaseId.H2Spec> by lazy { (h2specGenericCases + h2specHttp2Cases + h2specHpackCases).keys.toList() }

        fun fileName(id: CaseId.H2Spec): String = "${id.group.name.lowercase()}/${id.section}-${id.number}.rec"

        @Suppress("unused")
        private val groups = H2SpecGroup.entries

        /** The v5 SYNTHETIC file of [connections]: every event at time zero, so the same behaviour is the same bytes on any machine and run. */
        fun build(
            id: CaseId.H2Spec,
            verdict: CaptureVerdict,
            connections: List<List<Piece>>,
            memory: BufferFactory,
        ): PlatformBuffer {
            val recorder = Recorder(4.MiB, WhenFull.Stop)
            val on = Replaying.of(recorder, ZeroClock, memory) as Replaying.On
            val recorded = ArrayList<RecordedConnection>()
            for ((index, pieces) in connections.withIndex()) {
                val at = Where.Session("h2-server/${index + 1}")
                recorded += RecordedConnection(at, "http2-server/1", Origin.Unknown)
                val lane = on.lane(at, "h2")
                for (piece in pieces) {
                    when (piece) {
                        is Piece.In -> lane.tell("in", wrap(piece.bytes), 0)
                        is Piece.Out -> lane.tell("out", wrap(piece.header), 0)
                        Piece.End -> lane.tell("end")
                    }
                }
            }
            val provenance =
                Provenance(
                    ConformanceCase("h2spec", id.source),
                    ConformanceTool(
                        "h2spec",
                        "v2.6.0",
                        "70ac2294010887f48b18e2d64f5cccd48421fad1",
                        "157ee0de702e01ad40e752dbf074b366027e550c8e7504f9450da2809e279318",
                    ),
                    Licence("MIT", "META-INF/third-party/http2-testkit/h2spec.md"),
                    "h2-frames",
                    verdict,
                )
            val file =
                recorder.recording().recordConformance(
                    memory,
                    Connections.of(recorded),
                    provenance,
                    ConformanceEnds.loopback("127.0.0.1", "127.0.0.1"),
                )
            recorder.release()
            return file
        }

        private fun wrap(bytes: ByteArray): PlatformBuffer {
            val b = BufferFactory.managed().allocate(maxOf(bytes.size, 1).bytes)
            for (x in bytes) b.writeByte(x)
            b.resetForRead()
            return b
        }

        private fun copyOf(
            size: Int,
            fill: (com.ditchoom.buffer.WriteBuffer) -> Unit,
        ): PlatformBuffer {
            val b = BufferFactory.managed().allocate(maxOf(size, 1).bytes)
            fill(b)
            b.resetForRead()
            return b
        }

        private object ZeroClock : Clock {
            override fun now(): Nanos = Nanos(0)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }
    }
}
