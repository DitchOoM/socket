package com.ditchoom.io.testkit

import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A contract suite's tests start through the kit's own entry point, which records where they started: the marker names a test of the
 * suite (here every test of [BidiStreamContract], whose factory checks the marker as the test makes its fixture), not the one before.
 */
class ContractRunsRecordTheirTestTests :
    BidiStreamContract(
        object : ContractFactory<BidiPair> {
            override suspend fun create(): BidiPair {
                val start = assertIs<TestStartMarker.Start.At>(TestStartMarker.current())
                assertTrue(
                    "BidiStreamContract" in start.frames,
                    "the marker names a test of the contract suite that is running, but holds:\n${start.frames}",
                )
                val (left, right) = memoryStreamPair()
                return BidiPair(left, right)
            }
        },
    )

class TestStartMarkerTests {
    @Test
    fun aRecordedStartIsDescribedWithItsFrames() {
        TestStartMarker.record(Throwable())
        val start = assertIs<TestStartMarker.Start.At>(TestStartMarker.current())
        assertTrue("aRecordedStartIsDescribedWithItsFrames" in start.frames, start.frames)
        assertTrue(start.frames in TestStartMarker.describe())
    }
}
