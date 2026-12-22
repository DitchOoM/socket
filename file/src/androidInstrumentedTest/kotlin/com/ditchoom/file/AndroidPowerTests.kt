package com.ditchoom.file

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/** The battery of a device, with what the device believes of it set by its own `dumpsys battery` and put back. */
@RunWith(AndroidJUnit4::class)
class AndroidPowerTests {
    private fun shell(command: String) {
        val answer = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        // Read to its end: the command is over then.
        ParcelFileDescriptor.AutoCloseInputStream(answer).use { while (it.read() >= 0) Unit }
    }

    private suspend fun powerWith(vararg settings: String): Power {
        for (setting in settings) shell("dumpsys battery set $setting")
        // The broadcast goes out before the queue the next command waits for is empty.
        shell("am wait-for-broadcast-idle")
        return PowerSource.System.read()
    }

    @Test
    fun theLastBatteryBroadcastSaysWhichPowerItIs() =
        runBlocking {
            try {
                assertEquals(Power.BatteryNotLow, powerWith("level 80", "present 1"))
                assertEquals(Power.BatteryLow, powerWith("level 5"))
                assertEquals(Power.NoBattery, powerWith("level 80", "present 0"))
            } finally {
                shell("dumpsys battery reset")
            }
        }
}
