package com.ditchoom.socket.quic.sim

import com.ditchoom.socket.quic.loadQuicheApi
import kotlin.test.Test

/** This module's test JVM puts the simulation image first, so the engine it loads is `libquiche_sim`. */
class QuicheSimLibraryTests {
    @Test
    fun thePinLinksTheLibraryTheEngineLoaded() {
        // The engine's binding loads libquiche_sim; the pin library then resolves to that image, and calling into
        // it reaches the exports only that library has.
        loadQuicheApi()
        val pin = QuicheSimLibrary.randomPin()
        pin.setThreadRandomState(SEED)
        pin.clearThreadRandomState()
    }

    private companion object {
        const val SEED = 0x5eed0017L
    }
}
