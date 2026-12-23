@file:OptIn(com.ditchoom.tcp.natives.InternalTcpNatApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.OffCaller
import com.ditchoom.tcp.natives.HostErrnoTable
import com.ditchoom.tcp.natives.TcpNatLibrary

internal actual fun hostErrnoTable(): JdkErrnoTable = HostErrnoTable.current

/** The table, and on the hosts whose connections call the natives (Linux, macOS) the library, which the table alone loads only on Linux. */
internal actual fun prepareFailureMapping(on: OffCaller): Boolean {
    val table = HostErrnoTable.prepare(on)
    val os = System.getProperty("os.name").lowercase()
    val natives = if ("linux" in os || "mac" in os || "darwin" in os) TcpNatLibrary.load(on) else NO_NATIVES_HERE
    return table && natives
}

/** A host whose connections call no native: nothing to load, so nothing is owed. */
private const val NO_NATIVES_HERE = true
