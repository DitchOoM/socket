package com.ditchoom.io.loop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HostProcessorsTests {
    @Test
    fun aQuotaIsRoundedUpToWholeCpus() {
        assertEquals(CpuQuota.Limited(2), cpuQuotaOf("200000 100000\n"))
        assertEquals(CpuQuota.Limited(3), cpuQuotaOf("250000 100000"))
        assertEquals(CpuQuota.Limited(1), cpuQuotaOf("50000 100000"))
    }

    @Test
    fun noQuotaAllowsEveryCpu() {
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf("max 100000\n"))
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf(""))
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf("garbage"))
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf("100000 0"))
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf("-1 100000"))
        assertEquals(CpuQuota.Unlimited, cpuQuotaOf("1 2 3"))
    }

    @Test
    fun theSmallestOfOnlineAffinityAndQuotaWins() {
        assertEquals(8, processorsAvailable(8, 8, CpuQuota.Unlimited))
        assertEquals(2, processorsAvailable(8, 8, CpuQuota.Limited(2)))
        assertEquals(4, processorsAvailable(8, 4, CpuQuota.Limited(6)))
        assertEquals(3, processorsAvailable(8, 3, CpuQuota.Unlimited))
        assertEquals(8, processorsAvailable(8, 8, CpuQuota.Limited(64)))
        assertEquals(1, processorsAvailable(1, 0, CpuQuota.Unlimited))
        assertEquals(8, processorsAvailable(8, 0, CpuQuota.Unlimited), "an affinity that is unknown limits nothing")
    }

    @Test
    fun theAffinityListCountsItsCpus() {
        assertEquals(4, cpusAllowedIn("Name:\tx\nCpus_allowed:\tf\nCpus_allowed_list:\t0-3\nMems_allowed:\t1\n"))
        assertEquals(6, cpusAllowedIn("Cpus_allowed_list:\t0-3,8,10\n"))
        assertEquals(1, cpusAllowedIn("Cpus_allowed_list:\t5"))
        assertEquals(0, cpusAllowedIn(""))
        assertEquals(0, cpusAllowedIn("Cpus_allowed_list:\t3-1"))
        assertEquals(0, cpusAllowedIn("Cpus_allowed_list:\tx"))
    }

    @Test
    fun aProcessHasTwoLoopsFromFourProcessorsOnAndFourFromSixteen() {
        val loops = listOf(1, 2, 3, 4, 6, 8, 12, 16, 64).associateWith { loopsFor(it) }
        assertEquals(mapOf(1 to 1, 2 to 1, 3 to 1, 4 to 2, 6 to 2, 8 to 2, 12 to 3, 16 to 4, 64 to 4), loops)
    }

    @Test
    fun thisHostHasAtLeastOneProcessor() {
        assertTrue(hostProcessors() >= 1)
    }
}
