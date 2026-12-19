package com.ditchoom.quic.quiche.core.testing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What [EndOfRun] says of the runs a test run ends with: the resident ones are named, one run more is a retention. */
class PoolOutEndTests {
    @Test
    fun aRunThatEndsWithOnlyItsResidentRunsIsClean() {
        val end = assertIs<EndOfRun.Clean>(EndOfRun.judge(resident = 538, total = 538))
        assertTrue("538 of them resident by design" in end.line() && "80 copy slots" in end.line(80), end.line(80))
    }

    @Test
    fun oneRunAboveTheResidentOnesIsARetentionAndTheLineSaysHowMany() {
        val end = assertIs<EndOfRun.Retained>(EndOfRun.judge(resident = 538, total = 539))
        assertEquals(1, end.excess)
        assertTrue("538 resident by design" in end.line() && "+ 1 left by classes" in end.line(), end.line())
    }

    @Test
    fun aRunThatEndsBelowItsResidentCountIsClean() {
        assertIs<EndOfRun.Clean>(EndOfRun.judge(resident = 538, total = 530))
    }
}
