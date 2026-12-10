package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.transport.DescriptorTable
import java.net.BindException
import java.net.NoRouteToHostException
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A socket the JDK opens (the core's stack on Windows) refuses a bind or a route with a `SocketException`, not qnet's
 * [NativeSocketRefusal]: an entry point answers both as a value (CI Windows JVM: a serve on a taken port escaped as
 * `BindException: Address already in use: bind`).
 */
class SocketOpenRefusalTests {
    @Test
    fun theJdksSocketRefusalsAreRefusalsAndOtherFailuresAreNot() {
        val bind = BindException()
        assertSame(bind, assertIs<QuicSocketFault.OpenRefused>(faultOf(bind)).thrown)
        assertIs<QuicSocketFault.OpenRefused>(faultOf(NoRouteToHostException()))
        assertIs<QuicSocketFault.OpenRefused>(faultOf(NativeSocketRefusal(SocketRefusal.EAddrInUse)))
        assertEquals<SocketOpenRefusal>(SocketOpenRefusal.NotARefusal, socketOpenRefusalOf(IllegalStateException()))
    }

    @Test
    fun theJdksFullDescriptorTableIsNamed() {
        val process = assertIs<QuicSocketFault.DescriptorsExhausted>(faultOf(SocketException("Too many open files")))
        assertEquals(DescriptorTable.Process, process.exhaustion.table)
        val system = assertIs<QuicSocketFault.DescriptorsExhausted>(faultOf(SocketException("Too many open files in system")))
        assertEquals(DescriptorTable.System, system.exhaustion.table)
    }

    private fun faultOf(thrown: Throwable): QuicSocketFault = assertIs<SocketOpenRefusal.Refused>(socketOpenRefusalOf(thrown)).fault
}
