@file:OptIn(com.ditchoom.tcp.natives.InternalTcpNatApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.tcp.natives.HostErrnoTable

internal actual fun hostErrnoTable(): JdkErrnoTable = HostErrnoTable.current

internal actual fun prepareFailureMapping() = HostErrnoTable.prepare()
