package com.ditchoom.socket.quic

/** JVM member of [PtoProbeTestSuite]; the backend is whichever `-PquicheJvmBackend` selected. */
class JvmPtoProbeTests : PtoProbeTestSuite() {
    override fun simEnv(): MigrationSimEnv = jvmMigrationSimEnv()
}
