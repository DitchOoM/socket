package com.ditchoom.quic.quiche

/** JVM member of [PtoProbeTestSuite]; the backend is whichever `-PquicheJvmBackend` selected. */
class JvmPtoProbeTests : PtoProbeTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()
}
