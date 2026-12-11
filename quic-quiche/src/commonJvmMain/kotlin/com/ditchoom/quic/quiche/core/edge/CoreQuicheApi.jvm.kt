package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.loadQuicheApi

/** The JNI or FFM binding; the first load extracts and loads the native library, which is why only the lane loads it. */
internal actual fun OnSetupLane.loadCoreQuicheApi(): QuicheApi = loadQuicheApi()
