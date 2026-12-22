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
                val source = testIdentifier.source.orElse(null)
                if (source is MethodSource) AllocationExplained.print(source, failure)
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

/**
 * A failed allocation gate says which classes it allocated and where. After the verdict is in (the first measurement's, never changed),
 * this repeats the failed test, its own failure swallowed, through test-shared's `AllocationRecorder` (compiled into the tests of every
 * module with JVM tests; found by name, so a module without it has nothing to say). The recorder runs the repeat under an allocation
 * recording as often as sampling needs and answers the classes, sizes and call sites measured inside the gate's windows. The answer
 * is printed next to the failed number and kept as `<method>.allocations.txt` in the bundle's directory. Only a failed test of an allocation
 * class, or one whose failure came through `AllocationWindows`, is repeated; nothing runs on a passing test.
 */
internal object AllocationExplained {
    private val recorder: Result<Class<*>> = runCatching { Class.forName("com.ditchoom.testshared.AllocationRecorder") }

    private val before = setOf("Before", "BeforeEach", "BeforeTest")
    private val after = setOf("After", "AfterEach", "AfterTest")

    private fun methodsNamed(
        type: Class<*>,
        names: Set<String>,
    ): List<java.lang.reflect.Method> =
        generateSequence(type) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .filter { m -> m.parameterCount == 0 && m.annotations.any { it.annotationClass.java.simpleName in names } }
            .onEach { it.isAccessible = true }
            .toList()

    fun print(
        source: MethodSource,
        failure: Throwable,
    ) {
        val recorder = recorder.getOrElse { return }
        val gate = source.className.contains("Allocation") || failure.stackTraceToString().contains("AllocationWindows")
        if (!gate) return
        val text =
            runCatching {
                val type = Class.forName(source.className)
                val test = type.getDeclaredMethod(source.methodName).also { it.isAccessible = true }
                val setups = methodsNamed(type, before)
                val teardowns = methodsNamed(type, after)
                val again =
                    Runnable {
                        try {
                            val instance = type.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
                            try {
                                setups.forEach { it.invoke(instance) }
                                test.invoke(instance)
                            } finally {
                                teardowns.forEach { runCatching { it.invoke(instance) } }
                            }
                        } catch (_: Throwable) {
                            // The repeat of a failed gate fails again: that is the point; the first measurement is the verdict.
                        }
                    }
                recorder.getMethod("explain", Runnable::class.java).invoke(null, again) as String
            }.getOrElse { "ALLOCATION EXPLAINED: could not repeat the test (${it.javaClass.simpleName}); the verdict above stands" }
        System.err.println(text)
        val dir = System.getProperty("core.flight.dir") ?: return
        runCatching {
            val directory = java.io.File(dir, source.className.substringAfterLast('.')).also { it.mkdirs() }
            java.io.File(directory, source.methodName + ".allocations.txt").writeText(text)
        }
    }
}
