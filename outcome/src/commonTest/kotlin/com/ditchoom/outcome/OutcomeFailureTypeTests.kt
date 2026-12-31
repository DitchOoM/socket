package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The second type parameter: what a call says it can fail with, read by the compiler and free at run time. */
class OutcomeFailureTypeTests {
    @Test
    fun aNarrowOutcomeIsAWideOne() {
        val narrow: Outcome<Int, DeadlinePassed> = Outcome.failed(DeadlinePassed(3))
        val wide: Outcome<Int, Failure> = narrow
        assertEquals("f", wide.fold({ "v" }, { "f" }))
    }

    @Test
    fun noFailureIsNothing() {
        val ok: Outcome<String, Nothing> = Outcome.ok("v")
        val wide: Outcome<String, Failure> = ok
        assertEquals("v", wide.fold({ it }, { "f" }))
        val unit: Outcome<Unit, Nothing> = Outcome.Ok
        assertEquals("ok", unit.fold({ "ok" }, { it }))
    }

    @Test
    fun foldHandsTheNarrowTypeToNo() {
        val failed: Outcome<Int, DeadlinePassed> = Outcome.failed(DeadlinePassed(9))
        assertEquals(9L, failed.fold({ -1L }, { it.bytesTaken }))
    }

    @Test
    fun getOrElseAndOrReturnKeepTheNarrowType() {
        val failed: Outcome<Int, DeadlinePassed> = Outcome.failed(DeadlinePassed(4))
        assertEquals(4, failed.getOrElse { it.bytesTaken.toInt() })

        fun pick(o: Outcome<Int, DeadlinePassed>): Long {
            val value = o.orReturn { return it.bytesTaken }
            return -value.toLong()
        }
        assertEquals(4L, pick(failed))
        assertEquals(-1L, pick(Outcome.ok(1)))
    }

    @Test
    fun twoCallsWithDifferentFailuresMeetAtTheCommonType() {
        val a: Outcome<Int, DeadlinePassed> = Outcome.failed(DeadlinePassed(1))
        val b: Outcome<Int, Busy> = Outcome.failed(Busy(BusyKind.Queue))
        val both = listOf(a, b)
        val seen = both.map { o -> o.fold({ "v" }, { it::class.simpleName }) }
        assertEquals(listOf("DeadlinePassed", "Busy"), seen)
    }

    @Test
    fun theFailureIsTheSameObjectWithOrWithoutTheParameter() {
        val why = End.PeerFinished
        val wide: Outcome<Int, Failure> = Outcome.failed(why)
        assertSame(why, wide.fold({ null }, { it }))
    }
}
