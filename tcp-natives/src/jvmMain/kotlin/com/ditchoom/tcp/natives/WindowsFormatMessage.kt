@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/**
 * The JDK 17 tier of Windows' message lookup: no `java.lang.foreign`, so no table, and the mapping reads the JDK's English words
 * (documented: a non-English Windows on JDK 17 sees an unmapped failure where a full descriptor table, a refusal or a reset is meant).
 * The JDK 21 tier shadows this class and asks kernel32.
 */
@InternalTcpNatApi
object WindowsFormatMessage {
    fun table(): JdkErrnoTable =
        JdkErrnoTable.Unavailable("the Windows message table needs JDK 21 (java.lang.foreign); the JDK's English words are read")
}
