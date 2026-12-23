@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable

/** bionic's `strerror` is English only (no locale catalogs), so the English words are exact there. */
internal actual fun hostErrnoTable(): JdkErrnoTable = JdkErrnoTable.NotLocalized

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun prepareHostErrnoTable(on: com.ditchoom.io.OffCaller): Boolean = true
