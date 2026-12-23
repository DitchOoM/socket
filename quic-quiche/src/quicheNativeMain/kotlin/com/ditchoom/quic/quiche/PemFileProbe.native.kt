@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread

internal actual fun pemFileAt(path: String): PemFile {
    val file = fopen(path, "re")
    if (file == null) return if (errno == ENOENT || errno == ENOTDIR) PemFile.NotFound else PemFile.Unreadable
    try {
        return memScoped {
            val head = allocArray<ByteVar>(PEM_HEAD_BYTES + 1)
            val read = fread(head, 1.toULong(), PEM_HEAD_BYTES.toULong(), file).toInt()
            // fopen succeeds on a directory; the first read is what fails there.
            if (read == 0 && platform.posix.ferror(file) != 0) return@memScoped PemFile.Unreadable
            head[read] = 0
            if (head.toKString().contains(PEM_ARMOUR)) PemFile.Armoured else PemFile.Plain
        }
    } finally {
        fclose(file)
    }
}
