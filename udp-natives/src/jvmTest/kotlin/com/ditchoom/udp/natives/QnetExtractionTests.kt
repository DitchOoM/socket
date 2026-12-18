@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.io.File
import java.nio.file.Files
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
        if (runCatching { QnetHost.ofThisJvm() }.isFailure) return // no library for this host
        val first = File(QnetLibrary.extractedPath())
        val before = Files.getLastModifiedTime(first.toPath())
        Thread.sleep(50) // longer than the file system's timestamp granularity
        val second = File(QnetLibrary.extractedPath())
        assertEquals(first, second, "a second ask extracted to another file")
        assertEquals(before, Files.getLastModifiedTime(second.toPath()), "the second ask wrote the file again, under whoever mapped it")
    }
}
