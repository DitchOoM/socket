package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileSystemException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The JDK tells most errors by their text alone, in the language of the system. */
class JvmFailureTests {
    private val at = FilePath.of("/f").fold({ it }, { error("$it") })

    private val german =
        mapOf(
            28 to "Auf dem Ger\u00E4t ist kein Speicherplatz mehr verf\u00FCgbar",
            24 to "Zu viele offene Dateien",
            30 to "Das Dateisystem ist nur lesbar",
            1 to "Die Operation ist nicht erlaubt",
        )

    private fun told(
        reason: String,
        words: Map<Int, String> = emptyMap(),
        numbers: ErrorNumbers = ErrorNumbers.Linux,
    ): Failure = reasonFailure(at, reason, numbers) { words[it].orEmpty() }

    @Test
    fun anErrorInTheUsersLanguageIsTheSameFailure() {
        assertEquals(ByteCount.ZERO, assertIs<FileFailure.NoSpace>(told(german.getValue(28), german)).written)
        assertIs<FileFailure.OutOfDescriptors>(told(german.getValue(24), german))
        assertSame(FileFailure.ReadOnlyVolume, told(german.getValue(30), german))
        assertIs<FileFailure.AccessDenied>(told(german.getValue(1), german))
        // Windows has numbers of its own: 112 is a full disk, and 28 a printer without paper.
        val windows =
            mapOf(
                112 to "Es steht nicht genug Speicherplatz auf dem Datentr\u00E4ger zur Verf\u00FCgung",
                28 to "Der Drucker hat kein Papier mehr",
            )
        assertIs<FileFailure.NoSpace>(told(windows.getValue(112), windows, ErrorNumbers.Windows))
        assertIs<FileFailure.PlatformSaid>(told(windows.getValue(28), windows, ErrorNumbers.Windows))
        assertEquals("Eingabe-/Ausgabefehler", assertIs<FileFailure.PlatformSaid>(told("Eingabe-/Ausgabefehler", german)).detail)
        assertIs<FileFailure.PlatformSaid>(told(""))
    }

    @Test
    fun englishNeedsNoTable() {
        assertIs<FileFailure.AccessDenied>(told("Operation not permitted"))
        assertEquals("/f", assertIs<FileFailure.NotEmpty>(told("Directory not empty")).path.text)
        assertEquals(
            com.ditchoom.io.DescriptorTable.System,
            assertIs<FileFailure.OutOfDescriptors>(told("Too many open files in system")).why.table,
        )
    }

    /** The words come from the same library the JDK takes them from: what it says of a missing file is what the table has for that number. */
    @Test
    fun theSystemsWordsAreTheOnesTheJdkUses() {
        if (Runtime.version().feature() < 21 || System.getProperty("os.name").startsWith("Windows")) return // Windows: the next test
        val dir = Files.createTempDirectory("words")
        val said =
            try {
                Files.newByteChannel(dir, java.nio.file.StandardOpenOption.WRITE).close()
                error("a directory was opened to write")
            } catch (e: FileSystemException) {
                e.reason
            }
        assertEquals(said, SystemWords.of(21))
    }

    /**
     * The same on every system, Windows included, where a directory opened to write is refused without words: the JDK puts the
     * words of error 2 (no such file) in the message of the exception for a file that is not there.
     */
    @Test
    fun theSystemsWordsOfAMissingFileAreTheOnesTheJdkPutsInItsMessage() {
        if (Runtime.version().feature() < 21) return
        val missing = Files.createTempDirectory("words").resolve("not-there").toFile()
        val message =
            try {
                java.io.FileInputStream(missing).close()
                error("a file that is not there was opened")
            } catch (e: java.io.FileNotFoundException) {
                e.message.orEmpty()
            }
        val words = SystemWords.of(2)
        assertTrue(words.isNotEmpty(), "the system has words for error 2")
        assertTrue(message.endsWith("($words)"), "the JDK's message `$message` ends with the words `$words`")
    }

    @Test
    fun aListingThatBreaksOffSaysWhy() {
        assertEquals(
            "Input/output error",
            assertIs<FileFailure.PlatformSaid>(DirectoryIteratorException(IOException("Input/output error")).toFailure(at)).detail,
        )
    }

    @Test
    fun aFileTheSystemGuardsIsAccessDenied() =
        runBlocking {
            if (!System.getProperty("os.name").startsWith("Mac")) return@runBlocking
            val file = Files.createTempFile("guarded", null)

            fun flag(value: String) = check(ProcessBuilder("chflags", value, file.toString()).start().waitFor() == 0)
            flag("uchg")
            try {
                val path = FilePath.of(file.toString()).fold({ it }, { error("$it") })
                assertIs<FileFailure.AccessDenied>(FileSystem.System.delete(path).fold({ error("deleted") }, { it }))
            } finally {
                flag("nouchg")
                Files.delete(file)
            }
        }
}
