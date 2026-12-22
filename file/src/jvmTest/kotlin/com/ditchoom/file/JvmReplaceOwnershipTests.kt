package com.ditchoom.file

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

/** `replace` and ownership on the JVM; see [ReplaceOwnershipContract] for how a case is set up. */
class JvmReplaceOwnershipTests : ReplaceOwnershipContract() {
    override fun env(name: String): String = System.getenv(name).orEmpty()

    override fun ownershipOf(path: String): Triple<Long, Long, Int> {
        val p = Paths.get(path)
        return try {
            val uid = (Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int).toLong()
            val gid = (Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int).toLong()
            Triple(uid, gid, (Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 511)
        } catch (e: UnsupportedOperationException) {
            // Android has the posix view only: the bits, not the numbers.
            val have = Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)
            Triple(-1L, -1L, PosixFilePermission.entries.filter { it in have }.sumOf { 256 shr it.ordinal })
        }
    }

    override fun namesIn(dir: String): List<String> =
        Files.list(Paths.get(dir)).use { stream ->
            stream.map { it.fileName.toString() }.toList()
        }
}

/** Runs the cases of [ReplaceOwnershipContract] from a plain `main`, for the container lane that has no test runner. */
object ReplaceOwnershipMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val tests = JvmReplaceOwnershipTests()
        tests.rootKeepsOwnerGroupAndBits()
        tests.anotherUsersFileIsRefusedAndLeftAsItWas()
        tests.aGroupTheUserIsNotInLosesItsBits()
        tests.aVolumeThatKeepsNoBitsStillReplaces()
        println("ReplaceOwnershipMain: ${System.getenv("REPLACE_CASE")} ok")
    }
}
