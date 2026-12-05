package com.ditchoom.socket.testkit.walk

import com.ditchoom.socket.testkit.trace.TraceEvent
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The path marks of a Fold walk, both lanes, cut from their connection traces: the active path went quiet, a rebind
 * opened a socket on a fresh port (`Moved`), the old path answered 200 ms later and the rebind gave its move up. The
 * walk read the move as still probing until a real handoff 343 s later.
 */
class WalkPathTests {
    private val v4 =
        listOf(
            "v1 177257187796 PATH_STATE Silent - 0",
            "v1 177268561859 PATH_STATE Rebind - 0",
            "v1 177276929984 PATH_STATE Moved - 0",
            "v1 177477618682 PATH_STATE Answering - 0",
            "v1 177477618682 PATH_STATE RebindGaveUp - 0",
        )

    private val v6 =
        listOf(
            "v1 177232581182 PATH_STATE Silent - 0",
            "v1 177238048317 PATH_STATE Rebind - 0",
            "v1 177240985088 PATH_STATE Moved - 0",
            "v1 177304214098 PATH_STATE Answering - 0",
            "v1 177304214098 PATH_STATE RebindGaveUp - 0",
        )

    @Test
    fun aMoveARebindGaveUpIsNoLongerProbing() {
        for ((lane, lines) in listOf("v4" to v4, "v6" to v6)) {
            val walk = walkOf(lines)
            assertTrue(WalkPath.Probing in walk, "$lane: the rebind's move was never read as probing: $walk")
            assertNotEquals<WalkPath>(WalkPath.Probing, walk.last(), "$lane: the move the rebind gave up is still read as probing: $walk")
        }
    }

    private fun walkOf(lines: List<String>): List<WalkPath> =
        TraceEvent
            .parseAll(lines)
            .filterIsInstance<TraceEvent.PathState>()
            .map { WalkPath.of(it) }
            .filter { it != WalkPath.Unrelated }
}
