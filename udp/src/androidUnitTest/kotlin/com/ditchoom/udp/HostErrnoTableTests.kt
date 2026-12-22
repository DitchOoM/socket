@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Android's unit tests run on the host's JVM without qnet, which an Android application has in its own archive: there is no table, and it says why. */
class HostErrnoTableTests {
    @Test
    fun aHostWithoutQnetSaysThatItHasNoTableAndWhy() {
        HostErrnoTable.prepare(
            com.ditchoom.io.OffCaller
                .vouchedOwnThread(),
        )
        val table = HostErrnoTable.current
        if (System.getProperty("os.name") == "Linux") {
            assertContains(assertIs<JdkErrnoTable.Unavailable>(table).reason, "add the udp-natives-")
        } else {
            assertEquals(JdkErrnoTable.NotLocalized, table)
        }
    }
}
