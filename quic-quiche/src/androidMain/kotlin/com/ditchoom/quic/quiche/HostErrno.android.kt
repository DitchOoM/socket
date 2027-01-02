package com.ditchoom.quic.quiche

import com.ditchoom.io.JdkErrnoTable

/** bionic's `strerror` is English only (no locale catalogs), so the English words are exact there. */
internal actual fun hostErrnoTable(): JdkErrnoTable = JdkErrnoTable.NotLocalized

internal actual fun prepareHostErrnoTable(on: com.ditchoom.io.OffCaller): Boolean = true
