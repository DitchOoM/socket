package com.ditchoom.socket.quic

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.socket.testkit.TEST_TIME_SCALE_ENV
import com.ditchoom.socket.testkit.testTimeScale
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The instrumented process inherits the device's environment, not the host's, so the build hands every run the host's
 * time scale as the instrumentation argument of the variable's name (1 when the host has none). The argument is
 * required: a run that was never handed it fails here instead of running its `.scaled` deadlines at scale 1.
 */
@RunWith(AndroidJUnit4::class)
class InstrumentedTimeScaleTests {
    @Test
    fun theScaleTheHostSetIsTheScaleTheSuitesUse() {
        val handed =
            assertNotNull(
                InstrumentationRegistry.getArguments().getString(TEST_TIME_SCALE_ENV),
                "the build did not hand the runner $TEST_TIME_SCALE_ENV",
            )
        val expected = handed.trim().toDoubleOrNull()?.coerceIn(1.0, 10.0) ?: 1.0
        assertEquals(expected, testTimeScale(), "$TEST_TIME_SCALE_ENV=$handed was handed to the runner")
    }
}
