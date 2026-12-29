@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.quic.trace.QlogFile
import java.io.File

internal actual fun deleteQlogFile(path: FilePath): QlogDeletion {
    val file = File(path.text)
    return if (file.delete() || !file.exists()) QlogDeletion.Deleted else QlogDeletion.Failed
}

internal actual fun appendQlogNote(
    path: FilePath,
    line: String,
) {
    val _ = runCatching { File(path.text).appendText(line + "\n") } // a note that cannot be written is lost, as the file is a diagnostic
}

internal actual fun listQlogFiles(dir: FilePath): List<QlogFile> =
    File(dir.text)
        .listFiles()
        .orEmpty()
        .filter { it.isFile }
        // Each file's time is read once: a file written during the sort would otherwise compare inconsistently.
        .flatMap { file ->
            val modified = file.lastModified()
            FilePath.of(file.path).fold({ listOf(modified to QlogFile(it, file.length().bytes)) }, { emptyList() })
        }.sortedBy { it.first }
        .map { it.second }

internal actual fun syncQlogFiles(): Boolean = loadQuicheApi().qlogSync()
