package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable

/** This process's [JdkErrnoTable]: the natives' table on a JVM, [JdkErrnoTable.NotLocalized] on Android (bionic's `strerror` is English only). */
internal expect fun hostErrnoTable(): JdkErrnoTable
