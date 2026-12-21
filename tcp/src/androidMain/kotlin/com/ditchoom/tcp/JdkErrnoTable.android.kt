package com.ditchoom.tcp

/** bionic's `strerror` is English only (no locale catalogs), so the English words are exact there. */
internal actual fun buildHostErrnoTable(): JdkErrnoTable = JdkErrnoTable.NotLocalized
