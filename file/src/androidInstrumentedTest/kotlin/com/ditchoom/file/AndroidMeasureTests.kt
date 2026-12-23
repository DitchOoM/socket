package com.ditchoom.file

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a first call and a read of 64 KiB on the main thread cost, each in a new process, written to the log under FILEMEASURE. Only when asked for
 * (`-e measure true`): it is a measurement and no check, and it takes minutes.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMeasureTests {
    private fun asked() = assumeTrue("not asked for", InstrumentationRegistry.getArguments().getString("measure") == "true")

    @Test
    fun firstCallsOfAProcess() {
        asked()
        repeat(15) { Log.i("FILEMEASURE", "first $it ${inANewProcess(StrictCases.FIRST_CALLS)}") }
    }

    @Test
    fun sixtyFourKibInMemory() {
        asked()
        Log.i("FILEMEASURE", "hit ${inANewProcess(StrictCases.HIT_64K)}")
    }

    @Test
    fun sixtyFourKibNotInMemory() {
        asked()
        Log.i("FILEMEASURE", "miss ${inANewProcess(StrictCases.MISS_64K)}")
    }
}
