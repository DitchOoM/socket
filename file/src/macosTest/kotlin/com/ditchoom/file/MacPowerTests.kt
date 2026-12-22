@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.refTo
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.fgets
import platform.posix.pclose
import platform.posix.popen
import kotlin.test.Test
import kotlin.test.assertEquals

/** The battery the system's functions tell is the one its own command names. */
class MacPowerTests {
    private fun pmset(): String {
        val command = popen("pmset -g batt", "r") ?: error("no pmset")
        val line = ByteArray(1024)
        val said = StringBuilder()
        while (fgets(line.refTo(0), line.size, command) != null) said.append(line.toKString())
        check(pclose(command) == 0) { "pmset failed" }
        return said.toString()
    }

    @Test
    fun aMacsBatteryIsTheOneItsOwnCommandNames() =
        runBlocking {
            val said = pmset()
            val percent =
                Regex("InternalBattery[^\\n]*?(\\d+)%")
                    .find(said)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            assertEquals(if (percent == null) Power.NoBattery else Power.ofBattery(percent), PowerSource.System.read(), said)
        }
}
