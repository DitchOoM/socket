package com.ditchoom.file

import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The step of a replace that gives the new file its bits by name, with what another user who may write the directory does just before it. */
class JvmSettleAccessTests {
    private fun mode(p: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS))

    private fun access(of: Path) =
        Access.Posix(
            PosixFilePermissions.fromString("rw-r--r--"),
            whoOwns(of, follow = true),
        )

    private fun first(p: Path): PosixFileAttributes = Files.readAttributes(p, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    @Test
    fun aLinkPutAtTheNewFilesNameBeforeTheChangeIsNeverFollowed() {
        assumeNotWindows("POSIX permissions to keep from a link")
        val d = Files.createTempDirectory("settle")
        val victim = Files.createTempDirectory("settle-victim").resolve("private-key")
        Files.write(victim, "secret".toByteArray())
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"))
        val p = d.resolve("f.replacing")
        Files.newByteChannel(p, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).close()
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"))
        val made = first(p)
        // The other user: moves the new file away and puts a link in its place.
        Files.move(p, d.resolve("taken"))
        Files.createSymbolicLink(p, victim)
        assertFailsWith<AccessDeniedException> { settleAccess(p, made, access(victim), "$victim") }
        assertEquals("rw-------", mode(victim), "the bits of a file that was never part of the replace")
    }

    @Test
    fun aRegularFileSwappedInAfterTheFirstReadIsNotAcceptedAsTheNewFile() {
        assumeNotWindows("POSIX permissions to settle")
        val d = Files.createTempDirectory("settle")
        val p = d.resolve("f.replacing")
        Files.newByteChannel(p, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).close()
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"))
        val made = first(p)
        Files.move(p, d.resolve("taken"))
        Files.newByteChannel(p, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).close()
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"))
        // The swapped-in file may still get the bits asked for (the window that remains, see settleAccess), but it is never taken for the new file.
        assertFailsWith<AccessDeniedException> { settleAccess(p, made, access(p), "$p") }
    }

    @Test
    fun theOwnerAndGroupOfAFileAreReadAsNumbersWhereTheJdkHasTheUnixView() {
        val f = Files.createTempFile("settle", "")
        assumeNotWindows("numbers of an owner and a group (the JDK's unix view)")
        val ids = assertIs<Who.Numbers>(whoOwns(f, follow = true), "numbers, not names: a name is looked up in the system's databases")
        assertEquals(Files.getAttribute(f, "unix:uid") as Int, ids.uid)
        assertEquals(Files.getAttribute(f, "unix:gid") as Int, ids.gid)
        assertIs<Who.Numbers>(access(f).who)
    }
}
