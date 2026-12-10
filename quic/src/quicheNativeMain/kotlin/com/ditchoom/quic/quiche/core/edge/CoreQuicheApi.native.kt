package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.CinteropQuicheApi
import com.ditchoom.quic.quiche.QuicheApi

/** The cinterop binding, linked into the binary. */
internal actual fun OnSetupLane.loadCoreQuicheApi(): QuicheApi = CinteropQuicheApi
