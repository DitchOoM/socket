package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.path.ClientPaths
import com.ditchoom.quic.quiche.core.path.PathState
import com.ditchoom.quic.quiche.core.path.QuicheFacts
import com.ditchoom.quic.quiche.core.path.ServerPaths
import com.ditchoom.quic.quiche.core.stream.ParkedReads
import com.ditchoom.quic.quiche.core.stream.StreamTable
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every connection holds one of each of these for as long as it lives, and one with a single path has no use for what several paths need. So
 * their sizes are pinned: a field that takes one past its size is bytes in every idle connection, and is seen here by the class that grew
 * rather than as a sum over ten thousand connections.
 */
class IdleConnectionLayoutTests {
    @Test
    fun whatEachConnectionHoldsKeepsItsSize() {
        val pinned =
            listOf(
                ServerPaths::class.java to 104L,
                ClientPaths::class.java to 48L,
                PathState::class.java to 40L,
                QuicheFacts::class.java to 24L,
                StreamTable::class.java to 88L,
                ParkedReads::class.java to 24L,
                ConnCounts::class.java to 24L,
            )
        assertEquals(
            pinned.map { (type, bytes) -> "${type.simpleName} $bytes" },
            pinned.map { (type, _) -> "${type.simpleName} ${shallowSize(type)}" },
        )
    }
}
