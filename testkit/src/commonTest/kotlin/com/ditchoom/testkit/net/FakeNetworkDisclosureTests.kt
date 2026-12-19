@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
class FakeNetworkDisclosureTests {
    @Test
    fun aSimulatedNetworkShowsEverythingByItself() =
        runTest {
            assertEquals(Disclosure.Default, TransportConfig.Default.disclosure)
            assertEquals(Disclosure.Everything, FakeNetwork(this).disclosure(TransportConfig.Default.disclosure))
        }
}
