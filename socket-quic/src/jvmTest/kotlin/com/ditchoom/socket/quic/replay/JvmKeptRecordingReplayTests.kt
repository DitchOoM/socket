package com.ditchoom.socket.quic.replay

import com.ditchoom.socket.quic.MigrationSimEnv
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import com.ditchoom.socket.testsuite.quic.recordMissingNativeLib
import kotlin.test.assertNotNull

/** JVM member of [KeptRecordingReplayTestSuite], on whichever `libquiche` binding `-PquicheJvmBackend` selected. */
class JvmKeptRecordingReplayTests : KeptRecordingReplayTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()

    override fun keptRecording(name: String): String =
        assertNotNull(this::class.java.classLoader.getResource("replay-recordings/$name"), "no kept recording $name").readText()

    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: UnsatisfiedLinkError) {
            recordMissingNativeLib(JvmKeptRecordingReplayTests::class, e)
        }
    }
}
