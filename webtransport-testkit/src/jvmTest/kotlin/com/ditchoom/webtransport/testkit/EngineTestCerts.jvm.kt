package com.ditchoom.webtransport.testkit

import com.ditchoom.quic.QuicTlsConfig

/** The JVM test task runs in the module directory, where the committed pair lives. */
internal fun engineTestTlsConfig(): QuicTlsConfig = QuicTlsConfig.of("testcerts/cert.crt", "testcerts/cert.key")
