package com.ditchoom.websocket

import com.ditchoom.address.Dial
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.websocket.conformance.Behavior
import com.ditchoom.websocket.conformance.allRows
import com.ditchoom.websocket.conformance.runRow
import com.ditchoom.websocket.conformance.tableOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.websocket.conformance.judge as judgeRow

/**
 * The real Autobahn|Testsuite against this client, once, on the JVM: the cross-check of the in-process port
 * (`conformance/`, where the verdicts of the spec are decided on every target). Every case of the fuzzingserver is echoed by
 * `WebSocket.connect` over a real TCP connection; then the fuzzingserver's own verdict for each case is
 *  1. judged on its own ([judge]): OK, NON-STRICT and INFORMATIONAL pass, anything else is red and names the case; a case in
 *     [excludedCases] must not pass; the number of cases that ran is asserted;
 *  2. compared with what the ported row of the same id comes to ([compareWithPort]): a case only one side has, or one the two
 *     judge differently, is red.
 *
 * Runs only with `-PintegrationTests` and a fuzzingserver at `AUTOBAHN_HOST:AUTOBAHN_PORT` (default 9001) whose report directory is
 * `AUTOBAHN_REPORTS_DIR` (the one holding `clients/index.json`). `AUTOBAHN_TAKEOVER=reset` offers no context takeover both ways
 * instead of [PerMessageDeflate.Default]'s kept windows.
 */
class AutobahnClientTest {
    private val host = System.getenv("AUTOBAHN_HOST") ?: "127.0.0.1"
    private val port = System.getenv("AUTOBAHN_PORT")?.toInt() ?: 9001
    private val reset = System.getenv("AUTOBAHN_TAKEOVER") == "reset"
    private val agent = System.getenv("AUTOBAHN_AGENT") ?: if (reset) "$AGENT-reset" else AGENT
    private val transport = TcpConnection.transport(Dial(host, port), ClientTls.Plaintext, config = TransportConfig.Default)
    private val compression =
        if (reset) PerMessageDeflate.Default.withClient(Takeover.Reset).withServer(Takeover.Reset) else PerMessageDeflate.Default
    private val hostField = if (':' in host) "[$host]:$port" else "$host:$port"

    private fun request(path: String) = WsRequest(hostField, path).withHandshakeWithin(30.seconds)

    @Test
    fun allCases() {
        if (System.getProperty("integrationTests") != "true") {
            println("AutobahnClientTest SKIPPED: needs -PintegrationTests and a fuzzingserver")
            return
        }
        runBlocking(Dispatchers.Default) {
            val count =
                WebSocket.connect(transport, request("/getCaseCount")) { ws ->
                    ws
                        .read { it.text() }
                        .message()
                        .trim()
                        .toInt()
                }
            val stuck = mutableListOf<Int>()
            var ran = 0
            val started = System.nanoTime()
            for (case in 1..count) {
                // A hang guard for a case that never ends: it is named red. A healthy case ends by itself, in the close handshake.
                val end =
                    withTimeoutOrNull(CASE_LIMIT) {
                        WebSocket.connect(
                            transport,
                            request("/runCase?case=$case&agent=$agent").withCompression(compression),
                            WsCloseCode.Decoder,
                            Limits.Default,
                        ) { ws -> ws.readEach { m -> ws.send(m.bytes, m.kind).fold({}, {}) } }
                    }
                if (end == null) stuck += case else ran++
            }
            println("AUTOBAHN ran $ran of $count cases as $agent in ${(System.nanoTime() - started) / 1_000_000_000} s")
            val flushed = WebSocket.connect(transport, request("/updateReports?agent=$agent")) { ws -> ws.readEach { } }
            println("reports written: $flushed")
            assertTrue(stuck.isEmpty(), "cases that never ended: $stuck")
            assertEquals(count, ran, "cases that ran")
            val verdicts = readVerdicts(count)
            println(AutobahnVerdict.table(verdicts))
            val judged = judge(verdicts, count, EXPECTED_CASES, excludedCases)
            judged.excludedAsExpected.forEach { println("  $it") }
            val ported = portedBehaviors()
            println("the port holds ${ported.size} rows")
            val problems = judged.problems + compareWithPort(verdicts, ported)
            assertTrue(
                problems.isEmpty(),
                "the real suite is red in ${problems.size} places ($agent):\n" + problems.joinToString("\n") { "  $it" },
            )
        }
    }

    /** What each ported row comes to when its whole script is read at once, by case id: the in-process table's own verdict. */
    private fun portedBehaviors(): Map<String, String> =
        allRows.associate { row ->
            val case = tableOf("compare", listOf(row)).cases.single()
            val behavior = judgeRow(row, runRow(row, case.script.played(Split.Whole)))
            row.id.text to
                when (behavior) {
                    Behavior.Ok -> "OK"
                    Behavior.NonStrict -> "NON-STRICT"
                    Behavior.Informational -> "INFORMATIONAL"
                    is Behavior.Failed -> "FAILED"
                }
        }

    private fun readVerdicts(expected: Int): List<AutobahnVerdict> {
        val dir = File(System.getenv("AUTOBAHN_REPORTS_DIR") ?: "../test-harness/autobahn/reports")
        val index = File(dir, "clients/index.json")
        // The server writes the index after /updateReports closes: wait until it holds all the cases of this run.
        val deadline = System.nanoTime() + 30_000_000_000L
        var read: AutobahnIndex? = null
        while (System.nanoTime() < deadline) {
            read =
                index
                    .takeIf {
                        it.isFile && it.length() > 0
                    }?.let {
                        // swallowed-cause-ok: the index is read again until it is whole or the deadline passes
                        runCatching {
                            readAutobahnIndex(it.readText(), agent)
                        }.getOrNull()
                    }
            if (read is AutobahnIndex.Read && read.verdicts.size >= expected) break
            Thread.sleep(250)
        }
        return when (read) {
            is AutobahnIndex.Read -> read.verdicts
            is AutobahnIndex.NoCases -> throw NoCasesRecorded(read.agent, index.path)
            null -> throw AssertionError("no readable report index at ${index.absolutePath}")
        }
    }

    private companion object {
        const val AGENT = "SansIoJVM"

        /** The cases of Autobahn|Testsuite 0.8.2, the version of the pinned image (`getCaseCount`). */
        const val EXPECTED_CASES = 517
        val CASE_LIMIT = 300.seconds
    }
}

/** The fuzzingserver's index holds no cases for an agent: nothing ran, which is not a pass. */
internal class NoCasesRecorded(
    val agent: String,
    val index: String,
) : AssertionError() {
    override fun toString(): String = "NoCasesRecorded($agent, $index)"
}

/**
 * The cases this client is not judged on, each with why. Empty means the client passes every case of the suite. A case listed
 * here must still not pass: when one starts to pass the run is red until its line is removed.
 */
internal val excludedCases: List<Excluded> = emptyList()
