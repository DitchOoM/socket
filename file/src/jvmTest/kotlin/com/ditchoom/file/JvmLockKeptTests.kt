package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A lock that was taken and could not be recorded is not kept: nobody would find it again to end it. */
class JvmLockKeptTests {
    @Test
    fun aLockWhoseFileCannotBeLookedAtAgainIsGivenBack() =
        runBlocking {
            val dir = Files.createTempDirectory("lock-kept")
            try {
                val path = FilePath.of(dir.toString()).fold({ it }, { error("$it") })
                var looks = 0
                val locks =
                    JvmLocks(FileLane(Dispatchers.IO, capacity = 4).oneAtATime()) { file ->
                        // The first look is before the lock, the second after it.
                        if (++looks == 2) throw IOException("the disk did not answer") else identityOf(file)
                    }
                assertIs<FileFailure>(locks.lock(path).fold<Any>({ it }, { it }))
                assertEquals(2, looks, "the look after the lock is the one that failed")
                assertIs<FileLock>(locks.lock(path).fold<Any>({ it }, { it })).release()
            } finally {
                dir.toFile().deleteRecursively().let { }
            }
        }
}
