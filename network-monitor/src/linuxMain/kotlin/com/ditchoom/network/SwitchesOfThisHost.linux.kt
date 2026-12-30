package com.ditchoom.network

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir

@OptIn(ExperimentalForeignApi::class)
internal actual fun interfaceEntries(iface: String): List<String> {
    val directory = opendir("/sys/class/net/$iface") ?: return emptyList()
    try {
        return buildList {
            while (true) add((readdir(directory) ?: break).pointed.d_name.toKString())
        }
    } finally {
        closedir(directory).let { } // read only: nothing can be lost
    }
}
