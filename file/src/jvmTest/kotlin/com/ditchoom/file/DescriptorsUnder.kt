package com.ditchoom.file

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * How many descriptors of this process are open on [folder] or on something in it, a file that is gone included. The count of the whole
 * process says nothing about one call: the JVM opens files of its own at any moment (its recorder, a jar). Linux alone names what a
 * descriptor is open on; elsewhere this answers 0 and the tests' other checks stand.
 */
internal fun descriptorsUnder(folder: Path): Int {
    val table = Paths.get("/proc/self/fd")
    if (!Files.isDirectory(table)) return 0
    val root = folder.toRealPath().toString()
    return Files.list(table).use { all ->
        all
            .filter { entry ->
                // swallowed-cause-ok: a descriptor that was closed since the listing has no link to read any more
                val target = runCatching { Files.readSymbolicLink(entry).toString() }.getOrDefault("")
                target == root || target.startsWith("$root/")
            }.count()
            .toInt()
    }
}
