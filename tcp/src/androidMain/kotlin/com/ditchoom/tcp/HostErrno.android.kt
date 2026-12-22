package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable

/** bionic's `strerror` is English only (no locale catalogs), so the English words are exact there. */
internal actual fun hostErrnoTable(): JdkErrnoTable = JdkErrnoTable.NotLocalized

/** Nothing is loaded for the mapping on Android: all of it is kept from the start. */
@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun prepareFailureMapping(on: com.ditchoom.io.OffCaller): Boolean = true
