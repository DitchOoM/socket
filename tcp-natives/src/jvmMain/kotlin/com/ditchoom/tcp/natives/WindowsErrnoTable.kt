@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/**
 * The words Windows gives the Winsock errors in the language the JDK uses, so a JDK socket exception's message can be read as an
 * errno on a non-English Windows. This is the JDK 17 tier: it has no `java.lang.foreign`, so there is no table and the mapping reads
 * the English words (documented: a non-English Windows on JDK 17 sees an unmapped failure where a full descriptor table, a refusal or a
 * reset is meant). The JDK 21 tier shadows this class and builds the table.
 */
@InternalTcpNatApi
object WindowsErrnoTable {
    fun build(): JdkErrnoTable =
        JdkErrnoTable.Unavailable("the Windows message table needs JDK 21 (java.lang.foreign); the JDK's English words are read")
}
