package com.ditchoom.quic.quiche

/** JVM member of [KeyUpdateTestSuite]; the backend is whichever `-PquicheJvmBackend` selected. */
class JvmKeyUpdateTests : KeyUpdateTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()
}
