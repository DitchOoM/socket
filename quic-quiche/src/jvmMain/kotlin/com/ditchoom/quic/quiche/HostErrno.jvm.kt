@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/**
 * JDK 17 (the base classes; JDK 21+ loads the multi-release tier's `HostErrno.jvm.kt` instead). The libc texts are read through
 * `java.lang.foreign`, which JDK 17 does not have, and this module's own JNI library carries no `strerror` export, so a Linux
 * host is [JdkErrnoTable.Unavailable] here and the English words are read. Known limit: a non-English `LC_MESSAGES` on JDK 17
 * maps no EMFILE/ENFILE from the text. Darwin's libc is not localized and Windows words its errors its own way.
 */
internal actual fun hostErrnoTable(): JdkErrnoTable =
    if (System.getProperty("os.name") == "Linux") {
        JdkErrnoTable.Unavailable("JDK 17 has no java.lang.foreign and quic-quiche's JNI library has no strerror")
    } else {
        JdkErrnoTable.NotLocalized
    }

/** Nothing to build on JDK 17; the multi-release tier's shadow of this file builds libc's table. */
@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun prepareHostErrnoTable(on: com.ditchoom.io.OffCaller): Boolean = true
