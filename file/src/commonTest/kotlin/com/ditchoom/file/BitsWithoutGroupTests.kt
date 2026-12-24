package com.ditchoom.file

import kotlin.test.Test
import kotlin.test.assertEquals

/** The bits a new file gets when its group is not the old file's: the others never get more than the old group had. */
class BitsWithoutGroupTests {
    @Test
    fun theOthersAreCutToWhatTheOldGroupHad() {
        assertEquals(384, bitsWithoutGroup(388)) // 0604 -> 0600: the old group was shut out and stays out
        assertEquals(448, bitsWithoutGroup(453)) // 0705 -> 0700
        assertEquals(388, bitsWithoutGroup(420)) // 0644 -> 0604: the group could read, so the others may
        assertEquals(455, bitsWithoutGroup(511)) // 0777 -> 0707
        assertEquals(384, bitsWithoutGroup(416)) // 0640 -> 0600
    }

    @Test
    fun theOwnersBitsAreKept() {
        assertEquals(448, bitsWithoutGroup(448))
        assertEquals(384, bitsWithoutGroup(384))
    }
}
