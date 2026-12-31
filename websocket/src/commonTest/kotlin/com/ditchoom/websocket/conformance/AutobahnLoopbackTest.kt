package com.ditchoom.websocket.conformance

import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A selection of the Autobahn rows over a real loopback TCP connection ([LoopbackRow]), on every target that can listen on a socket
 * (a page cannot: the browser lane runs only `*BrowserTest`, and this test says so if it is ever started there). Judged by the rows' own
 * judge; the number of rows that ran is asserted, so a selection that came out empty can never look green.
 *
 * The selection is bounded in time: from the sections the rows that need no waiting for a pause (every one of them is one burst of
 * the server's bytes), a few of the compressed cases of sections 12 and 13, and from section 9 the 16 MiB message whole, as text and
 * as binary, and in fragments of 1 MiB, as text and as binary: that section over real sockets once found that direct memory ran out.
 */
class AutobahnLoopbackTest {
    @Test
    fun theSelectedRowsOverARealConnectionAreJudgedAsTheTablesJudgeThem() =
        runTest(timeout = 20.minutes) {
            val rows = selection()
            assertTrue(rows.size == EXPECTED_ROWS, "the selection holds ${rows.size} rows, not $EXPECTED_ROWS")
            val wrong = ArrayList<String>()
            var ran = 0
            withContext(Dispatchers.Default) {
                for (row in rows) {
                    val behavior =
                        try {
                            LoopbackRow(row).play(this)
                        } catch (unsupported: UnsupportedOperationException) {
                            recordSkip(
                                AutobahnLoopbackTest::class,
                                SkipReason.TransportUnavailable("no listening socket here: $unsupported"),
                            )
                            return@withContext
                        }
                    ran++
                    if (behavior is Behavior.Failed) wrong += "${row.id.text} (${row.what}): ${behavior.why}"
                }
            }
            if (ran == 0) return@runTest
            println("AUTOBAHN loopback: $ran rows over a real connection")
            assertEquals(rows.size, ran, "rows that ran")
            assertTrue(
                wrong.isEmpty(),
                "rows the loopback run judges wrong (${wrong.size} of $ran):\n" + wrong.joinToString("\n") { "  $it" },
            )
        }

    private companion object {
        /** The number of rows [selection] makes, from the pinned case list: a change of the tables or of the selection says so here. */
        const val EXPECTED_ROWS = 256
    }
}

private fun big(
    id: String,
    from: AutobahnRow,
    fragment: Int?,
): AutobahnRow =
    AutobahnRow(
        AutobahnId.of(id),
        "${from.what} (16M${fragment?.let { ", in fragments of ${it / (1024 * 1024)}M" } ?: ""}) over a real socket",
        from.steps,
        from.tail,
        from.autoClose,
        from.expect,
        from.bulk!!.let { Bulk(it.binary, it.pattern, it.length, fragment, null) },
    )

/** The rows the loopback run plays. */
internal fun selection(): List<AutobahnRow> {
    fun hasPause(row: AutobahnRow) = row.steps.any { it is Step.Pause }
    val plain =
        allRows.filter { row ->
            row.id.parts.first() in listOf(1, 2, 3, 4, 5, 6, 7, 10) &&
                row.bulk == null &&
                row.deflate == null &&
                !hasPause(row) &&
                row.steps.sumOf { (it as? Step.Frame)?.payload?.size ?: 0 } <= 128 * 1024
        }
    // the smallest message of each compressed group (12.x and 13.x: one file under one accept)
    val deflated = allRows.filter { it.deflate != null && it.id.parts.last() == 1 }
    val whole = listOf("9.1.6", "9.2.6").map { id -> allRows.first { it.id == AutobahnId.of(id) } }
    val fragments = whole.mapIndexed { i, row -> big("9.9.${i + 1}", row, 1024 * 1024) }
    return plain + deflated + whole + fragments
}
