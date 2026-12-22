package com.ditchoom.tcp

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the JDK's words for a refused accept mean for the listener: a passing shortage, one dropped connection, or its own failure. */
class AcceptRefusalTests {
    @Test
    fun aFullDescriptorTableAndNoMemoryOrBuffersAreShortagesThatPass() {
        for (text in listOf(
            "Too many open files",
            "Too many open files in system",
            "Cannot allocate memory",
            "No buffer space available",
        )) {
            assertEquals(AcceptRefusal.Shortage, acceptRefusal(IOException(text)), text)
        }
        assertEquals(AcceptRefusal.Shortage, acceptRefusal(IOException("accept failed", IOException("Too many open files"))))
    }

    @Test
    fun anAbortedOrForbiddenConnectionIsDroppedAlone() {
        for (text in listOf("Software caused connection abort", "Operation not permitted")) {
            assertEquals(AcceptRefusal.Dropped, acceptRefusal(IOException(text)), text)
        }
    }

    @Test
    fun anythingElseIsTheListeningSocketsOwnFailure() {
        assertEquals(AcceptRefusal.ListenerFailed, acceptRefusal(IOException("Invalid argument")))
        assertEquals(AcceptRefusal.ListenerFailed, acceptRefusal(IOException("Bad file descriptor")))
    }
}
