@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/**
 * This process's libc texts, the errno behind a JDK socket exception's message in any language (the same table `:tcp` reads):
 * libc's `strerror_r` through `java.lang.foreign` on JDK 21+ (Unavailable on 17), [JdkErrnoTable.NotLocalized] on Android.
 */
internal expect fun hostErrnoTable(): JdkErrnoTable

/** Builds the table [hostErrnoTable] reads, where there is one to build: before a socket is opened, never where a failure is mapped. */
@OptIn(com.ditchoom.io.InternalIoApi::class)
internal expect fun prepareHostErrnoTable(on: com.ditchoom.io.OffCaller): Boolean
