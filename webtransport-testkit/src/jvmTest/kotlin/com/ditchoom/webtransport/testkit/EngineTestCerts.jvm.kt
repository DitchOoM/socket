package com.ditchoom.webtransport.testkit

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf

/** The JVM test task runs in the module directory, where the committed pair lives. */
internal fun engineTestTlsConfig(): QuicTlsConfig =
    QuicTlsConfig.of(pemIdentity(pathOf("testcerts/cert.crt"), pathOf("testcerts/cert.key")))
