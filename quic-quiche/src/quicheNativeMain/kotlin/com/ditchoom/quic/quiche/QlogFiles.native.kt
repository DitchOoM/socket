@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.file.path.FilePath
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.ENOENT
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.remove

internal actual fun deleteQlogFile(path: FilePath): QlogDeletion =
    if (remove(path.text) == 0 || errno == ENOENT) QlogDeletion.Deleted else QlogDeletion.Failed

internal actual fun appendQlogNote(
    path: FilePath,
    line: String,
) {
    val file = fopen(path.text, "ae") ?: return
    try {
        fputs(line + "\n", file)
    } finally {
        fclose(file)
    }
}

internal actual fun syncQlogFiles(): Boolean = CinteropQuicheApi.qlogSync()
