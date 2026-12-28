package com.ditchoom.benchmark.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the shipped baseline profile buys: a cold start of :benchmark-android-app through the first request of one kind, measured with no
 * AOT compilation at all versus with the baseline profile installed. The app calls reportFullyDrawn() right after that request, so
 * timeToFullDisplayMs is that span. One launch does one kind (the app's `scenario` extra): the first TCP round trip, the first QUIC
 * round trip, and the first HTTP/1.1, HTTP/2 and HTTP/3 request over TLS. The app ships no profile of its own, only the libraries' merged
 * ones, so the difference is what this library's AARs contribute (the libraries must be built with the profile: -PbaselineProfileBundle).
 * Library code is a small part of a real app's startup, so expect a modest effect; the comparison says how modest.
 *
 * A manual measurement, never a gate: run it with the class named by
 * `-Pandroid.testInstrumentationRunnerArguments.class=com.ditchoom.benchmark.baselineprofile.FirstRequestBenchmark`.
 */
@RunWith(AndroidJUnit4::class)
class FirstRequestBenchmark {
    @get:Rule
    val rule = MacrobenchmarkRule()

    @Test fun tcpWithoutProfile() = measure("tcp", CompilationMode.None())

    @Test fun tcpWithBaselineProfile() = measure("tcp", PROFILE)

    @Test fun quicWithoutProfile() = measure("quic", CompilationMode.None())

    @Test fun quicWithBaselineProfile() = measure("quic", PROFILE)

    @Test fun http2WithoutProfile() = measure("h2", CompilationMode.None())

    @Test fun http2WithBaselineProfile() = measure("h2", PROFILE)

    @Test fun http1WithoutProfile() = measure("h1", CompilationMode.None())

    @Test fun http1WithBaselineProfile() = measure("h1", PROFILE)

    @Test fun http3WithoutProfile() = measure("h3", CompilationMode.None())

    @Test fun http3WithBaselineProfile() = measure("h3", PROFILE)

    private fun measure(
        scenario: String,
        mode: CompilationMode,
    ) = rule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = mode,
        startupMode = StartupMode.COLD,
        iterations = 15,
        setupBlock = { pressHome() },
    ) {
        startActivityAndWait { it.putExtra("scenario", scenario) }
        awaitWorkload()
    }

    private companion object {
        val PROFILE = CompilationMode.Partial(BaselineProfileMode.Require)
    }
}
