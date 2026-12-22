package com.ditchoom.onebrc.over

import com.ditchoom.onebrc.OneBrc
import com.ditchoom.onebrc.generateDataset
import com.ditchoom.onebrc.onebrcDeleteFile
import com.ditchoom.onebrc.onebrcTempFile
import com.ditchoom.onebrc.onebrcWriteText
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whatever the size of the pieces, each line is seen once: the solver over its mapping, which has tests of its own, says what is right. */
class OverFilesTests {
    @Test
    fun aLineCutByAPieceIsSeenOnce() =
        runTest {
            val path = onebrcTempFile("pieces")
            onebrcWriteText(path, "Hamburg;12.0\nB;-9.9\nBulawayo;8.9\nHamburg;-0.1\nB;0.0\n")
            try {
                val expected = OneBrc.solveFile(path, workers = 1)
                for (piece in 1..60) {
                    assertEquals(expected, overReads(path, 2, piece, Upto.Table), "$piece")
                    assertEquals("5", overReads(path, 2, piece, Upto.Lines), "$piece")
                }
            } finally {
                onebrcDeleteFile(path)
            }
        }

    @Test
    fun manyLinesAnswerAsTheSolverDoes() =
        runTest {
            val path = onebrcTempFile("many")
            generateDataset(path, rows = 100_000, seed = 3)
            try {
                val expected = OneBrc.solveFile(path, workers = 4)
                for (piece in listOf(4096, 65_536, 1 shl 20)) assertEquals(expected, overReads(path, 4, piece, Upto.Table), "$piece")
                compare(arrayOf("file=$path", "rounds=1", "workers=3", "rows=100000"))
            } finally {
                onebrcDeleteFile(path)
            }
        }
}
