package com.ditchoom.file

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/** `replace` keeps the old file's permissions on the JVM, where the file store has POSIX ones. */
class JvmReplaceKeepsModeTests : ReplaceKeepsModeContract() {
    @org.junit.Before
    fun onlyWhereThereAreModes() = assumeNotWindows("mode bits, owners or groups (the contract reads unix:mode and runs chmod)")

    override fun newDir(): String {
        val dir = Files.createTempDirectory("replace-mode")
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        return dir.toString()
    }

    override fun modeOf(path: String): Int = (Files.getAttribute(Paths.get(path), "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 4095

    override fun setMode(
        path: String,
        mode: Int,
    ) {
        // unix:mode is not settable, and the permission set has no setuid bit: chmod by the system's own tool.
        val code = ProcessBuilder("chmod", Integer.toOctalString(mode), path).start().waitFor()
        check(code == 0) { "chmod failed on $path" }
    }

    override fun groupOf(path: String): Long = (Files.getAttribute(Paths.get(path), "unix:gid") as Int).toLong()

    override fun giveToAnotherGroup(path: String): Long {
        val mine = groupOf(path)
        val id = ProcessBuilder("id", "-G").start()
        val listed = id.inputStream.bufferedReader().readText()
        val groups = listed.trim().split(" ").map { it.toLong() }
        val other = groups.firstOrNull { it != mine } ?: return -1
        check(ProcessBuilder("chgrp", other.toString(), path).start().waitFor() == 0) { "chgrp failed on $path" }
        return other
    }

    override fun makeLink(
        link: String,
        target: String,
    ) {
        Files.createSymbolicLink(Paths.get(link), Paths.get(target))
    }

    override fun isLink(path: String): Boolean = Files.isSymbolicLink(Paths.get(path))
}
