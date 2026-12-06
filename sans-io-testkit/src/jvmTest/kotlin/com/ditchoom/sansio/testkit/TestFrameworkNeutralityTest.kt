package com.ditchoom.sansio.testkit

import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.runner.JUnitCore
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [ContractSuite] is discovered and run whole by JUnit 4 and by JUnit 5 (Jupiter) alone, so a consumer on either works
 * (the kit brings neither framework). Counted against the suite's own test methods, so a check that lost one of its
 * two annotations fails here.
 */
class TestFrameworkNeutralityTest {
    private val checks = ContractSuite::class.java.methods.count { m -> m.annotations.any { it.annotationClass.simpleName == "Test" } }

    @Test
    fun junit4RunsEveryCheckOfTheSuite() {
        val result = JUnitCore.runClasses(LengthPrefixedContractTest::class.java)
        assertEquals(listOf(), result.failures.map { it.toString() })
        assertEquals(checks, result.runCount)
    }

    @Test
    fun junit5AloneRunsEveryCheckOfTheSuite() {
        val request =
            LauncherDiscoveryRequestBuilder
                .request()
                .selectors(DiscoverySelectors.selectClass(LengthPrefixedContractTest::class.java))
                // Jupiter only: the Vintage engine (JUnit 4 on the platform) is not on this classpath, and must not count.
                .filters(
                    org.junit.platform.launcher.EngineFilter
                        .includeEngines("junit-jupiter"),
                ).build()
        val summary = SummaryGeneratingListener()
        LauncherFactory.create().execute(request, summary)
        val s = summary.summary
        assertEquals(listOf(), s.failures.map { "${it.testIdentifier.displayName}: ${it.exception}" })
        assertEquals(checks.toLong(), s.testsSucceededCount)
    }

    @Test
    fun everyCheckCarriesBothFrameworksAnnotations() {
        val methods = ContractSuite::class.java.methods.filter { m -> m.isAnnotationPresent(org.junit.Test::class.java) }
        val jupiter = methods.filter { it.isAnnotationPresent(org.junit.jupiter.api.Test::class.java) }
        assertEquals(methods.map { it.name }.sorted(), jupiter.map { it.name }.sorted())
        assertEquals(true, methods.size >= 10, "found ${methods.size} checks")
    }
}
