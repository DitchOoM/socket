package com.ditchoom.io.testkit.datagram

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The sample link, on a queue in memory, keeps every rule of the contract. */
class MemoryDatagramLinkContractTests : DatagramLinkContract() {
    override suspend fun rig(): DatagramLinkRig = MemoryDatagramRig()
}

/** A link that breaks a rule on purpose fails the kit, and the message names the rule: a kit that cannot fail is no kit. */
class BrokenDatagramLinksFailTheContractTests {
    private suspend fun failing(
        fault: MemoryDatagramLink.Fault,
        rule: suspend (DatagramLinkRig) -> Unit,
    ): String {
        val rig = MemoryDatagramRig(fault)
        try {
            return assertFailsWith<AssertionError> { rule(rig) }.message.orEmpty()
        } finally {
            rig.dispose()
        }
    }

    @Test
    fun aLinkThatForgetsToWakeFailsTheWakeRule() =
        runTest {
            val said = failing(MemoryDatagramLink.Fault.ForgetsToWake, DatagramLinkRules::wakes)
            assertTrue("did not wake its loop" in said, said)
        }

    @Test
    fun aLinkThatForgetsToWakeFailsTheCloseRule() =
        runTest {
            val said = failing(MemoryDatagramLink.Fault.ForgetsToWake, DatagramLinkRules::closeWakesWhatWaits)
            assertTrue("did not wake the loop" in said, said)
        }

    @Test
    fun aLinkThatForgetsRoomFailsTheRoomRule() =
        runTest {
            val said = failing(MemoryDatagramLink.Fault.ForgetsRoom, DatagramLinkRules::roomAgain)
            assertTrue("room came again" in said, said)
        }

    @Test
    fun aLinkThatTouchesMemoryAfterCloseFailsTheCloseRules() =
        runTest {
            val said = failing(MemoryDatagramLink.Fault.TouchesAfterClose, DatagramLinkRules::nothingIsTouchedAfterClose)
            assertTrue("after the close" in said, said)
            val told = failing(MemoryDatagramLink.Fault.TouchesAfterClose, DatagramLinkRules::theEndIsToldOnce)
            assertTrue("after the close" in told, told)
        }
}
