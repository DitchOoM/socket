@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The library file is extracted once. A binding that asks for its path again (the FFM binding after the JNI one has loaded the
 * file, as a JDK 21 test lane that runs both does) must find the file as it was, not truncated and written again under the
 * mapping the first binding holds: a loaded library whose pages are rewritten crashes the process inside `dlsym` (SIGSEGV in
 * `ld-linux`), on the machines whose file system shows the truncation to the loader.
 */
class QnetExtractionTests {
    @Test
    fun askingForThePathAgainDoesNotWriteTheLoadedFileAgain() {
        // swallowed-cause-ok: the failure is the answer: no native library is built for this host
        if (runCatching { QnetHost.ofThisJvm() }.isFailure) return // no library for this host
        val first = File(QnetLibrary.extractedPath())
        // Stamp the file with a time no write could give it: a second extraction would replace the stamp. No clock, no sleep.
        val stamp = FileTime.fromMillis(0)
        Files.setLastModifiedTime(first.toPath(), stamp)
        val second = File(QnetLibrary.extractedPath())
        assertEquals(first, second, "a second ask extracted to another file")
        assertEquals(stamp, Files.getLastModifiedTime(second.toPath()), "the second ask wrote the file again, under whoever mapped it")
    }
}
