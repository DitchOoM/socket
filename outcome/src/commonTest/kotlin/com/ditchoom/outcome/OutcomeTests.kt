package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OutcomeTests {
    @Test
    fun aValueFoldsToOk() {
        assertEquals("v:7", Outcome.ok(7).fold({ "v:$it" }, { "f" }))
        assertEquals("ok", Outcome.Ok.fold({ "ok" }, { "f" }))
    }

    @Test
    fun aFailureFoldsToNo() {
        val failed: Outcome<Int, Failure> = Outcome.failed(End.PeerFinished)
        assertEquals("f", failed.fold({ "v" }, { "f" }))
    }

    @Test
    fun aSuccessWhoseValueIsAFailureStaysASuccess() {
        val value: Failure = Busy(BusyKind.Queue)
        val o: Outcome<Failure, Failure> = Outcome.ok(value)
        assertSame(value, o.fold({ it }, { error("a success folded to no") }))
    }

    @Test
    fun getOrElseAnswersTheValueOrTheFallback() {
        assertEquals(5, Outcome.ok(5).getOrElse { -1 })
        val failed: Outcome<Int, Failure> = Outcome.failed(DeadlinePassed(0))
        assertEquals(-1, failed.getOrElse { -1 })
    }

    @Test
    fun orReturnLeavesOnAFailure() {
        fun pick(o: Outcome<Int, Failure>): String {
            val v = o.orReturn { f -> return "left:$f" }
            return "got:$v"
        }
        assertEquals("got:3", pick(Outcome.ok(3)))
        assertTrue(pick(Outcome.failed(End.WeFinished)).startsWith("left:Failure/End/ByUs/WeFinished"))
    }

    @Test
    fun aNullableValueIsAValue() {
        val o: Outcome<String?, Failure> = Outcome.ok(null)
        assertEquals("null", o.fold({ it.toString() }, { "f" }))
    }

    @Test
    fun toStringNamesTheValueOrThePath() {
        assertEquals("Outcome.Ok(7)", Outcome.ok(7).toString())
        assertEquals("Failure/DeadlinePassed(bytesTaken=4)", Outcome.failed(DeadlinePassed(4)).toString())
    }
}
