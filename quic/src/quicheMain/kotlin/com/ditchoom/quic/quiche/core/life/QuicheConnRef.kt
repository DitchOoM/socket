package com.ditchoom.quic.quiche.core.life

import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn

/** A connection's quiche handle and the api that serves it. Which file may call what is rule Q's; the pair grants nothing. */
internal class QuicheConnRef(
    val api: QuicheApi,
    val handle: QuicheConn,
)
