package com.ditchoom.quic.quiche.replay.conditions

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/**
 * Replays a recording (`.rec`, `socket-recording v5`) from `scripts/interop-to-sim` without installing it: `INTEROP_SCHEDULE=<file> ./gradlew
 * :quic-quiche:jvmSimTest --tests '*InteropScheduleFileTests*'`. Without the variable it does nothing.
 */
class InteropScheduleFileTests {
    @Test
    fun theSchedulesConnectionsAllCompleteTheirRequests() {
        val path = System.getenv("INTEROP_SCHEDULE")
        assumeTrue("INTEROP_SCHEDULE names no schedule file", !path.isNullOrBlank())
        InteropCellReplay.everyConnectionDownloads(InteropCellReplay.load(File(path)))
    }
}
