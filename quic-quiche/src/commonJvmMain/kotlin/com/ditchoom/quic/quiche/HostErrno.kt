@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/**
 * This process's libc texts, the errno behind a JDK socket exception's message in any language (the same table `:tcp` reads):
 * the natives' table on a JVM, [JdkErrnoTable.NotLocalized] on Android.
 */
internal expect fun hostErrnoTable(): JdkErrnoTable
