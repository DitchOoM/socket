package com.ditchoom.file

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

/** `replace` keeps the old file's permissions on the JVM, where the file store has POSIX ones. */
class JvmReplaceKeepsModeTests : ReplaceKeepsModeContract() {
    override fun newDir(): String {
        val dir = Files.createTempDirectory("replace-mode")
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        return dir.toString()
    }

    private val bits =
        listOf(
            PosixFilePermission.OWNER_READ to 256,
            PosixFilePermission.OWNER_WRITE to 128,
            PosixFilePermission.OWNER_EXECUTE to 64,
            PosixFilePermission.GROUP_READ to 32,
            PosixFilePermission.GROUP_WRITE to 16,
            PosixFilePermission.GROUP_EXECUTE to 8,
            PosixFilePermission.OTHERS_READ to 4,
            PosixFilePermission.OTHERS_WRITE to 2,
            PosixFilePermission.OTHERS_EXECUTE to 1,
        )

    override fun modeOf(path: String): Int {
        val have = Files.getPosixFilePermissions(Paths.get(path), LinkOption.NOFOLLOW_LINKS)
        return bits.filter { it.first in have }.sumOf { it.second }
    }

    override fun setMode(
        path: String,
        mode: Int,
    ) {
        Files.setPosixFilePermissions(Paths.get(path), bits.filter { mode and it.second != 0 }.map { it.first }.toSet())
    }

    override fun makeLink(
        link: String,
        target: String,
    ) {
        Files.createSymbolicLink(Paths.get(link), Paths.get(target))
    }

    override fun isLink(path: String): Boolean = Files.isSymbolicLink(Paths.get(path))
}
