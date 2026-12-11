package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testsuite.quic.recordMissingNativeLib

/** JVM member of [CaptureReplayTestSuite], on whichever `libquiche` binding `-PquicheJvmBackend` selected. */
class JvmCaptureReplayTests : CaptureReplayTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()

    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: UnsatisfiedLinkError) {
            recordMissingNativeLib(JvmCaptureReplayTests::class, e)
        }
    }
}
