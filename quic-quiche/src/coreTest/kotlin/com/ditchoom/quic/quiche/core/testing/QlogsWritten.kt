package com.ditchoom.quic.quiche.core.testing

import kotlin.test.assertTrue

/** Everything logged before this call is in its file, so a test reads it once: a record the library's writer missed is missing there. */
internal fun qlogsWritten() = assertTrue(platformQuicheApi().qlogSync(), "the qlog writer did not answer within its 2 s")
