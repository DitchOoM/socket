@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.sansio.ExperimentalSansIoApi
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan

/**
 * Every test of a JVM test task leaves a bundle when it fails ([FailureBundles]). A module opts in with one line in
 * `src/jvmTest/resources/META-INF/services/org.junit.platform.launcher.TestExecutionListener`; the JUnit Platform finds it with
 * `ServiceLoader`, so no test class opts in. A module with layers of its own (QUIC) lists a listener of its own that calls
 * [FailureBundles] with them.
 */
class FailureEvidenceListener : TestExecutionListener {
    override fun testPlanExecutionStarted(testPlan: TestPlan) = FailureBundles.keeping(FailureBundles.everyModulesLayers)

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (testIdentifier.isTest) FailureBundles.begin(nameOf(testIdentifier))
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!testIdentifier.isTest) return
        when (testExecutionResult.status) {
            TestExecutionResult.Status.SUCCESSFUL, TestExecutionResult.Status.ABORTED -> FailureBundles.passed()
            TestExecutionResult.Status.FAILED -> {
                val failure = testExecutionResult.throwable.orElseGet { NoFailureReported() }
                val written = FailureBundles.failed(nameOf(testIdentifier), failure)
                if (written !is EvidenceWritten.NoConnections) System.err.println("test failed\n" + written.note)
            }
        }
    }

    /** JUnit reported a failed test and no exception for it. */
    private class NoFailureReported : AssertionError("JUnit reported the test as failed and gave no exception")

    private fun nameOf(test: TestIdentifier): TestName =
        when (val source = test.source.orElse(null)) {
            is MethodSource -> TestName(source.className.substringAfterLast('.'), source.methodName)
            else -> TestName("unnamed", test.displayName)
        }
}

/**
 * [FailureEvidenceListener] for the tests of testkit itself: they drive the recording machinery, so nothing is begun or kept around
 * them; a failed test still writes its failure, its threads and a note that no layer facts were kept.
 */
class PlainFailureEvidenceListener : TestExecutionListener {
    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!testIdentifier.isTest || testExecutionResult.status != TestExecutionResult.Status.FAILED) return
        val failure = testExecutionResult.throwable.orElseGet { AssertionError("JUnit reported the test as failed and gave no exception") }
        val source = testIdentifier.source.orElse(null)
        val name =
            if (source is MethodSource) {
                TestName(source.className.substringAfterLast('.'), source.methodName)
            } else {
                TestName("unnamed", testIdentifier.displayName)
            }
        val written = FailureBundles.failedPlain(name, failure)
        if (written !is EvidenceWritten.NoConnections) System.err.println("test failed\n" + written.note)
    }
}
