package com.ditchoom.tcp

/** Every JDK we run on (17 and later) has ALPN on the engine, since Java 9. */
internal actual fun alpnOfThisRuntime(): EngineAlpn = EngineAlpn.Standard
