package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.loadQuicheApi

/** The JNI or FFM binding; the first load extracts and loads the native library, which is why only the lane loads it. */
internal actual fun OnSetupLane.loadCoreQuicheApi(): QuicheApi = loadQuicheApi()
