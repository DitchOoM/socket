package com.ditchoom.benchmark.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

internal const val TARGET_PACKAGE = "com.ditchoom.benchmark.app"

/**
 * Records the library methods :benchmark-android-app runs: its first requests (TCP round trips, a QUIC handshake, stream round trips,
 * stream-per-request), an app's file calls and its web requests (HTTP/1.1, HTTP/2 and HTTP/3 over TLS, a GET and a POST of a small JSON-like
 * body each). distributeBaselineProfile splits the result into the libraries' AARs. A step of the workload that is not as expected fails the
 * run: the app says "failed: ..." and [awaitWorkload] fails with it.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun firstRequests() =
        rule.collect(packageName = TARGET_PACKAGE, includeInStartupProfile = true) {
            pressHome()
            startActivityAndWait()
            awaitWorkload()
        }
}

/** The app shows "done" (or "failed: ..." with the reason) when its workload finishes; a failure fails the run at once. */
internal fun androidx.benchmark.macro.MacrobenchmarkScope.awaitWorkload() {
    val ended = device.wait(Until.findObject(By.text(Pattern.compile("done|failed.*", Pattern.DOTALL))), 180_000)
    if (ended == null) {
        val shown = device.findObject(By.pkg(TARGET_PACKAGE).depth(1))?.text
        error("the workload did not finish within 180 s (screen shows: $shown)")
    }
    check(ended.text == "done") { "the workload ${ended.text}" }
}
