package com.ditchoom.socket.quic

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.socket.testkit.TEST_TIME_SCALE_ENV
import com.ditchoom.socket.testkit.testTimeScale
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/**
 * The time scale a run hands the instrumented process, as the instrumentation argument of the variable's name, is the
 * one its `.scaled` deadlines use: the process inherits the device's environment, not the runner's, so the argument is
 * the only way the scale CI sets reaches it.
 */
@RunWith(AndroidJUnit4::class)
class InstrumentedTimeScaleTests {
    @Test
    fun theScaleTheRunnerWasHandedIsTheScaleTheSuitesUse() {
        val argument = InstrumentationRegistry.getArguments().getString(TEST_TIME_SCALE_ENV)
        val handed = argument?.trim()?.toDoubleOrNull()
        when (handed) {
            null -> Unit
            else -> assertEquals(handed.coerceIn(1.0, 10.0), testTimeScale(), "$TEST_TIME_SCALE_ENV=$handed was handed to the runner")
        }
    }
}
