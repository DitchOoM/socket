package com.ditchoom.file

import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** The battery by foreign calls says what the Mac's own command says of it. */
class JvmPowerTests {
    @Test
    fun aMacsBatteryIsTheOneItsOwnCommandNames() =
        runBlocking {
            if (!System.getProperty("os.name").startsWith("Mac") || Runtime.version().feature() < 21) return@runBlocking
            val command = ProcessBuilder("pmset", "-g", "batt").redirectErrorStream(true).start()
            val said = command.inputStream.bufferedReader().readText()
            check(command.waitFor(10, TimeUnit.SECONDS)) { "pmset did not end" }
            val percent =
                Regex("InternalBattery[^\\n]*?(\\d+)%")
                    .find(said)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            assertEquals(if (percent == null) Power.NoBattery else Power.ofBattery(percent), PowerSource.System.read(), said)
        }
}
