package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.testkit.flight.EvidenceWritten
import com.ditchoom.testkit.flight.TestFlights
import com.ditchoom.testkit.flight.TestName
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier

/**
 * Every JVM test's connections are recorded, including a test whose body runs no recorded wrapper, and a failing test
 * writes their flight recordings ([TestFlights]) and names the files on its error stream. A test whose recorded body
 * failed already wrote them and named them in its failure. The JUnit Platform finds this listener by `ServiceLoader`
 * (`META-INF/services/org.junit.platform.launcher.TestExecutionListener`), so no test class opts in.
 */
class FlightEvidenceListener : TestExecutionListener {
    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (testIdentifier.isTest) TestFlights.begin(nameOf(testIdentifier))
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!testIdentifier.isTest) return
        when (testExecutionResult.status) {
            TestExecutionResult.Status.SUCCESSFUL, TestExecutionResult.Status.ABORTED -> TestFlights.passed()
            TestExecutionResult.Status.FAILED -> {
                val written = TestFlights.failed(nameOf(testIdentifier))
                if (written !is EvidenceWritten.NoConnections) System.err.println("test failed\n" + written.note)
            }
        }
    }

    private fun nameOf(test: TestIdentifier): TestName =
        when (val source = test.source.orElse(null)) {
            is MethodSource -> TestName(source.className.substringAfterLast('.'), source.methodName)
            else -> TestName("unnamed", test.displayName)
        }
}
