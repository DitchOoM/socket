package com.ditchoom.testkit.app

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.testkit.flight.filePathOf
import com.ditchoom.testkit.flight.flightDirectory
import com.ditchoom.testkit.flight.makeDirectories
import com.ditchoom.testkit.flight.writeBytesFile

/**
 * Where [recordApp] writes: the file the developer asked for ([write]), and where a file that could not be scrubbed is kept
 * ([rawDirectory], outside the project). A test of the recording gives its own; [Disk] is the platform's files (none on JS in a browser or on wasm:
 * a write there is refused, and the recording is held back).
 */
interface AppFiles {
    /** Where files of real bytes that were not scrubbed are kept: a build directory the repository ignores. */
    val rawDirectory: FilePath

    /** Writes [bytes] (from position to limit, not moved) to [path], and its folders; false when it could not be written. */
    fun write(
        path: FilePath,
        bytes: ReadBuffer,
    ): Boolean

    /** The files of this platform. */
    object Disk : AppFiles {
        override val rawDirectory: FilePath get() = filePathOf(flightDirectory() + "/app-recordings")

        override fun write(
            path: FilePath,
            bytes: ReadBuffer,
        ): Boolean {
            val folder = path.text.substringBeforeLast('/', "")
            if (folder.isNotEmpty() && !makeDirectories(folder)) return false
            return writeBytesFile(path.text, bytes)
        }
    }
}
