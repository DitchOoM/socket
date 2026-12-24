package com.ditchoom.io.testkit

import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.PairClose
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A contract suite's tests start through the kit's own entry point, which records where they started: the marker a test finds as it makes
 * its fixture is one that test's own start recorded, never the one the test before it left. That is told by identity, which every platform
 * has: a browser bundle's stack names none of the suite's classes, so the text of the frames cannot say which suite a start belongs to
 * (that the frames name the test that recorded them is [TestStartMarkerTests]).
 */
class ContractRunsRecordTheirTestTests :
    BidiStreamContract(
        object : ContractFactory<BidiPair> {
            private var before: TestStartMarker.Start = TestStartMarker.Start.None

            // A test may make several pairs; they all belong to its one start.
            private var inTest = false

            override suspend fun dispose() {
                inTest = false
            }

            override suspend fun create(): BidiPair {
                val start = assertIs<TestStartMarker.Start.At>(TestStartMarker.current())
                assertTrue(
                    inTest || start !== before,
                    "the marker is the one the test before left: this test did not record its own start:\n${start.frames}",
                )
                before = start
                inTest = true
                val (left, right) = memoryStreamPair()
                return BidiPair(left, right, PairClose({ left.closeWrite() }, { left.reset(MemoryStreamCode(1)) }))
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
