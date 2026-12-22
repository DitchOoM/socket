@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** This lane has qnet on its class path (udp/build.gradle.kts), so a Linux host without its libc's texts is a loss, whatever the reason. */
class HostErrnoTableTests {
    @Test
    fun aLinuxHostReadsItsOwnLibcsTexts() {
        HostErrnoTable.prepare(
            com.ditchoom.io.OffCaller
                .vouchedOwnThread(),
        )
        val table = HostErrnoTable.current
        if (System.getProperty("os.name") == "Linux") {
            assertIs<JdkErrnoTable.Built>(table, "qn_strerror gave no table: $table ${(table as? JdkErrnoTable.Unavailable)?.reason}")
        } else {
            assertEquals(JdkErrnoTable.NotLocalized, table)
        }
    }
}
