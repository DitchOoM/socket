package com.ditchoom.quic.quiche

/** JVM member of [StreamPriorityTestSuite]; the backend is whichever `-PquicheJvmBackend` selected. */
class JvmStreamPriorityTests : StreamPriorityTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()
}
