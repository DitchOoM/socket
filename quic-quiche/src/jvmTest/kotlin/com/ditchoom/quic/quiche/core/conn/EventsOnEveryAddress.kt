package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.StubQuicheApi

/**
 * quiche's path events, each reported for whatever local address the path that is asked about holds: the stub
 * decodes no real sockaddr, so every endpoint of the rig reads as the same one. Counts the migrations taken.
 */
internal class EventsOnEveryAddress(
    private val inner: StubQuicheApi,
    val events: ArrayDeque<QuichePathEventType> = ArrayDeque(),
) : QuicheApi by inner {
    var migrations = 0
        private set

    /** The local sockaddr of every migration asked for, in order: which path each named. */
    val migratedTo = ArrayList<Long>()

    override fun connPathEventNext(
        conn: QuicheConn,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): QuichePathEventType? = events.removeFirstOrNull()

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome =
        inner.connMigrate(conn, localAddr, localLen, peerAddr, peerLen).also {
            migratedTo += localAddr
            if (it is MigrateOutcome.Migrated) migrations++
        }
}
