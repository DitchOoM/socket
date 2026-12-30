package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** `/dev/null` refuses both of Apple's syncs and takes a plain `fsync`, as a network volume does. */
class VolumeWithoutFullSyncTests {
    private val path = FilePath.of("/dev/null").fold({ it }, { error("$it") })

    @Test
    fun aVolumeThatKeepsNoLevelSaysSoAndTheFileGoesOn() =
        runBlocking {
            for (durability in listOf(Durability.Ordered, Durability.OnDisk)) {
                FileSystem.System
                    .append(path, Create.Existing) {
                        repeat(2) {
                            val why = assertIs<FileFailure.NotDurable>(sync(durability).fold({ error("claimed $it") }, { it }))
                            assertEquals(listOf(durability, Durability.InSystem), listOf(why.asked, why.reached))
                        }
                        val why = append("a".toReadBuffer(), durability).fold({ error("claimed $durability") }, { it })
                        assertEquals(Durability.InSystem, assertIs<FileFailure.NotDurable>(why.ofAppend(at = 0L, stored = 1)).reached)
                        append("b".toReadBuffer()).fold({ }, { error("no sync failed, so the file still takes bytes: $it") })
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            }
        }
}
