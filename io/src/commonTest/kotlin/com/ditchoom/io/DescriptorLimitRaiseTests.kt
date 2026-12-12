@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DescriptorLimitRaiseTests {
    @Test
    fun theSoftLimitRisesToTheHardLimit_orToTheCapWhereTheHardLimitIsHigherOrUnlimited() {
        assertEquals(1_048_576L, raisedSoftLimit(1024, DescriptorCeiling.Bounded(1_048_576), cap = 2_000_000))
        assertEquals(10_240L, raisedSoftLimit(256, DescriptorCeiling.Bounded(1_048_576), cap = 10_240))
        assertEquals(10_240L, raisedSoftLimit(256, DescriptorCeiling.Unlimited, cap = 10_240))
    }

    @Test
    fun theSoftLimitIsNeverLowered_andAnUnreadableHardLimitRaisesNothing() {
        assertNull(raisedSoftLimit(65_536, DescriptorCeiling.Bounded(65_536), cap = 1_000_000))
        assertNull(raisedSoftLimit(65_536, DescriptorCeiling.Bounded(4096), cap = 1_000_000))
        assertNull(raisedSoftLimit(20_000, DescriptorCeiling.Unlimited, cap = 10_240))
        assertNull(raisedSoftLimit(256, DescriptorCeiling.Unreadable, cap = 10_240))
    }
}
