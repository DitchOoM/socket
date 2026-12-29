package com.ditchoom.quic.quiche

/** JVM member of [MultipathCallsTestSuite]; the backend is whichever `-PquicheJvmBackend` selected. */
class JvmMultipathCallsTests : MultipathCallsTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()
}
