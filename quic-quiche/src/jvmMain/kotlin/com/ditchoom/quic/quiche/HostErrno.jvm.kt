@file:OptIn(InternalIoApi::class, com.ditchoom.tcp.natives.InternalTcpNatApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.tcp.natives.HostErrnoTable

internal actual fun hostErrnoTable(): JdkErrnoTable = HostErrnoTable.current
