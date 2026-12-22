@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TmpWinProbe {
    @Test
    fun probe() {
        val os = System.getProperty("os.name").orEmpty()
        if (!os.startsWith("Windows")) return
        val t = hostErrnoTable()
        println("PROBE table=${t::class.simpleName}")
        assertTrue(t is com.ditchoom.io.JdkErrnoTable.Built, "$t")
        val f = t.javaClass.getDeclaredField("texts"); f.isAccessible = true
        @Suppress("UNCHECKED_CAST") println("PROBE texts=" + (f.get(t) as Array<String>).joinToString(" | "))
        println("PROBE emfile(de)=${t.errnoOf("Zu viele offene Dateien")} refused(de)=${t.errnoOf("Verbindungsaufbau abgelehnt")} reset=${t.errnoOf("Eine vorhandene Verbindung wurde vom Remotehost geschlossen")}")
        assertEquals(24, t.errnoOf("Zu viele offene Dateien"))
    }
}
