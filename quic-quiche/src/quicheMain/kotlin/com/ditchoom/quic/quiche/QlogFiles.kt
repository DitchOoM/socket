package com.ditchoom.quic.quiche

import com.ditchoom.file.path.FilePath
import com.ditchoom.quic.trace.QlogFile

// The file operations a budgeted qlog needs beside quiche's own writes: delete what
// the budget dropped, append a line to the directory's notes, and list what an earlier process left.

/** Removes [path]; a file already gone counts as deleted, because the disk no longer holds it. */
internal expect fun deleteQlogFile(path: FilePath): QlogDeletion

/** Appends [line] and a newline to [path], creating it. Best effort: a note never takes a connection down. */
internal expect fun appendQlogNote(
    path: FilePath,
    line: String,
)

/** Every regular file directly in [dir] with its size, least recently modified first; none when [dir] cannot be read. */
internal expect fun listQlogFiles(dir: FilePath): List<QlogFile>

/** Waits until every record this process logged before the call is in its file, for 2 s at most ([QuicheApi.qlogSync] of the loaded library). */
internal expect fun syncQlogFiles(): Boolean

internal enum class QlogDeletion { Deleted, Failed }
