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
    fun anythingElseIsUnnamedAndToldWithItsText() {
        assertEquals(AcceptRefusal.Unnamed, acceptRefusal(IOException("Invalid argument")))
        assertEquals(AcceptRefusal.Unnamed, acceptRefusal(IOException("Bad file descriptor")))
        // the same shortage in another language is no word of ours: it is told with its text, not taken for the end of the listener
        assertEquals(AcceptRefusal.Unnamed, acceptRefusal(IOException("Zu viele offene Dateien")))
    }
}
