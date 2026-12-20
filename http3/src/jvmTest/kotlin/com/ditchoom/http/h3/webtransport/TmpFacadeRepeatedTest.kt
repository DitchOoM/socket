package com.ditchoom.http.h3.webtransport

import org.junit.runner.JUnitCore
import kotlin.test.Test
import kotlin.test.assertTrue

/** Temporary gate: the facade test class run twenty times in one JVM. */
class TmpFacadeRepeatedTest {
    @Test
    fun twentyRunsInOneJvm() {
        repeat(20) { round ->
            val result = JUnitCore.runClasses(Http3WebTransportFacadeTest::class.java)
            assertTrue(result.wasSuccessful(), "round $round: ${result.failures.joinToString { it.testHeader + " " + it.message }}")
        }
    }
}
