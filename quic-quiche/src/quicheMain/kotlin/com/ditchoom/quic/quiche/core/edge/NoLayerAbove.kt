package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.quic.QuicLeft
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where

/** No protocol above the connection: nothing to say before its close, nothing owed. */
internal object NoLayerAbove : QuicLayerAbove {
    override suspend fun finish() = Unit

    override fun owed(
        at: Where.Link,
        why: UnfinishedWhy,
        left: QuicLeft,
    ): List<Unfinished> = emptyList()
}
