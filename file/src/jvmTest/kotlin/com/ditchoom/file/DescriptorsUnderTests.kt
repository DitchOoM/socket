package com.ditchoom.file

import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals

/** The count that the descriptor lines of the file tests rest on. */
class DescriptorsUnderTests {
    @Test
    fun aFileOfTheFolderCountsAndOneOfAnotherDoesNot() {
        val folder = Files.createTempDirectory("counted")
        val other = Files.createTempDirectory("counted")
        val mine = Files.write(folder.resolve("f"), byteArrayOf(1))
        val strange = Files.write(other.resolve("f"), byteArrayOf(1))
        val named = Files.isDirectory(Paths.get("/proc/self/fd"))
        FileInputStream(strange.toFile()).use {
            assertEquals(0, descriptorsUnder(folder))
            FileInputStream(mine.toFile()).use { assertEquals(if (named) 1 else 0, descriptorsUnder(folder)) }
            assertEquals(0, descriptorsUnder(folder))
        }
    }
}
