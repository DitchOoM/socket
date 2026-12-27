package com.ditchoom.testsuite.failures

import com.ditchoom.outcome.Failure
import com.ditchoom.testkit.flight.recordedTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every failure of every module with its kind, and what everything of ours that reads a failure does with it: the HTTP client's `retry`, a
 * dial's, the reconnect plan with its rules of its own, a recording that is read back, the observer. `failures/answers.tsv` is the table: a
 * failure that is answered otherwise, and a kind that changed, is a changed line of it.
 *
 * `failures/before.tsv` is the same table made with the three facts and the two branches that the kinds took the place of, and
 * `failures/changes.tsv` lists each failure that is answered otherwise since, with one [Reason]. Nothing else changed. A failure made since
 * has no line there, and one that is gone has left both.
 */
class FailureAnswersTest {
    /** Why a failure is answered otherwise than it was with the facts and the branches. */
    private enum class Reason {
        /** Only its branch said something: every `Unavailable` passed, every `Rejected` did not. Now its own kind says it. */
        ITS_OWN_KIND,

        /**
         * A bug, or an error nobody has named. As the end of a link that was up it is that one link's: the next one starts afresh, as it does in a
         * live session.
         */
        UNNAMED_AS_THE_END_OF_A_LINK,

        /** It holds another failure and has the kind of that one, where it had an advice of its own that could contradict it. */
        AS_WHAT_IT_HOLDS,

        /** No link was made, by an answer that somebody may change: a session dials on, less and less often, as it does after a refused TCP dial. */
        A_DIAL_THAT_WAS_REFUSED,

        /** Nobody proved who answers: all of them are looked at again at the slowest pace, and none is an ordinary failure to connect. */
        NOBODY_PROVED,

        /** We can name what a person must change, so nothing of ours asks again as if it passed by itself. */
        A_PERSON_CAN,

        /** "When the network changes" was said of what is not this device's network: who waited for that waited for ever. */
        NOT_THIS_DEVICE,

        /** This device says that it has no network: the next one may do. */
        OFFLINE,

        /** No other network cures it: the call, or a defect here, is the reason. */
        NO_NETWORK_CURES_IT,

        /** It says how a stream or a connection ended, and stands among the broken rules only for its place in the family. */
        NO_RULE_BROKEN,

        /**
         * What the status means: 408 and 504 are slow, 502 has no connection behind it, and only what is full tells a wait. 407 and 511 want a
         * sign-in to the network.
         */
        HTTP_STATUS,

        /** Something is full and will not be: the server's connections (QUIC's CONNECTION_REFUSED), or our own lookups. */
        SERVER_IS_FULL,

        /** A QUIC server ended the handshake without an error of its own, or its application did, as one that restarts: nobody said no. */
        A_CLOSE_IS_NO_REFUSAL,

        /** A link that ended and may come back is a warning to who watches, as a dial that failed is. */
        AN_END_IS_NO_PROBLEM,
    }

    private val head = listOf("failure") + Answers.NAMES

    @Test
    fun everyFailureIsAnsweredAsTheTableSays() =
        recordedTest {
            val readers = Readers.of(backgroundScope)
            compared(Samples.all.map { (listOf(it.name) + readers.answersFor(it.value as Failure).columns).joinToString("\t") })
        }

    private fun compared(now: List<String>) {
        val shown = listOf(head.joinToString("\t")) + now
        File("build/failure-answers.tsv").writeText(shown.joinToString("\n", postfix = "\n"))
        val table = lines("answers")
        assertEquals(emptyList(), table - shown.toSet(), "in the table and not so")
        assertEquals(emptyList(), shown - table.toSet(), "so, and not in the table")
    }

    @Test
    fun whatIsAnsweredOtherwiseThanBeforeIsListedWithItsReason() {
        val before = rows("before")
        val now = rows("answers")
        val changed =
            before.filterKeys { it in now }.mapNotNull { (failure, then) ->
                val differ = head.filter { it in then && it !in Apart && then[it] != now.getValue(failure)[it] }
                if (differ.isEmpty()) null else failure to differ.joinToString { "$it: ${then[it]} > ${now.getValue(failure)[it]}" }
            }
        val listed = rows("changes")
        assertEquals(changed.toMap(), listed.mapValues { it.value.getValue("changed") })
        for ((failure, row) in listed) Reason.entries.single { it.name == row["why"] }.also { check(failure in now) }
        assertTrue("VersionNotSpoken" in now.keys - before.keys, "a server that does not speak the version was told as a wrong call")
        assertEquals(emptyList(), (before.keys - now.keys).filterNot { it.startsWith("QuicEndFacts") }, "an end needs no facts beside it")
    }

    /** What a session does live, it does in a replay: only how a request may be repeated is the HTTP client's own to know. */
    @Test
    fun aRecordingReadBackHasTheKindOfTheLiveOne() {
        for ((failure, row) in rows("answers")) {
            val back = row.getValue("read back")
            if (back == Answers.NONE || back.startsWith("same")) continue
            val live = listOf("kind", "retry", "http", "plan", "asked", "level").map { row.getValue(it) }
            val read = back.split("/", limit = live.size)
            assertEquals(live - row.getValue("http"), read - read[HTTP], failure)
        }
    }

    private fun lines(table: String): List<String> =
        checkNotNull(javaClass.getResource("/failures/$table.tsv")).readText().trimEnd().lines()

    private fun rows(table: String): Map<String, Map<String, String>> {
        val lines = lines(table).map { it.split("\t") }
        return lines.drop(1).associate { it.first() to lines.first().zip(it).toMap() }
    }

    private companion object {
        /** Which rows differ says itself in the first column; what a recording gives back has a test of its own. */
        val Apart = listOf("failure", "read back")
        const val HTTP = 2
    }
}
