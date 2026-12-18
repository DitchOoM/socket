package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.leakkit.LeakVerdicts
import com.ditchoom.testkit.flight.EvidenceWritten
import com.ditchoom.testkit.flight.LeakFlights
import com.ditchoom.testkit.flight.TestFlights
import com.ditchoom.testkit.flight.TestName
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.File

/**
 * Every JVM test's connections are recorded, including a test whose body runs no recorded wrapper, and a failing test
 * writes their flight recordings ([TestFlights]) and names the files on its error stream. A test whose recorded body
 * failed already wrote them and named them in its failure. The JUnit Platform finds this listener by `ServiceLoader`
 * (`META-INF/services/org.junit.platform.launcher.TestExecutionListener`), so no test class opts in.
 */
class FlightEvidenceListener : TestExecutionListener {
    /**
     * With the leak kit on, the recordings of a passed test stay until the next test begins, so that a test the kit names as a LEAK or
     * HELD (it settles after the test ended) has them copied beside the kit's report; every other test's are deleted then.
     */
    private val leaks = System.getProperty("leakkit.dir")?.let { LeakFlights(File(it)) }
    private val names = HashMap<String, TestName>()

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        val keeping = leaks ?: return
        LeakVerdicts.named = { id, finding -> names[id]?.let { keeping.named(it, finding) } }
    }

    override fun testPlanExecutionFinished(testPlan: TestPlan) {
        if (leaks == null) return
        LeakVerdicts.named = null
        leaks.end()
    }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (!testIdentifier.isTest) return
        val name = nameOf(testIdentifier)
        leaks?.begin()
        leaks?.let { names[testIdentifier.uniqueId] = name }
        TestFlights.begin(name)
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!testIdentifier.isTest) return
        when (testExecutionResult.status) {
            TestExecutionResult.Status.SUCCESSFUL, TestExecutionResult.Status.ABORTED ->
                if (leaks == null) {
                    TestFlights.passed()
                } else {
                    leaks.passed(nameOf(testIdentifier), TestFlights.passedKeeping())
                    // The kit has settled this test when the next one starts; its name is not needed after that.
                    names.keys.removeAll { it != testIdentifier.uniqueId }
                }
            TestExecutionResult.Status.FAILED -> {
                leaks?.begin()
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
