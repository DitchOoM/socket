@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.path.Made
import com.ditchoom.quic.quiche.core.path.SinglePath
import com.ditchoom.quic.quiche.trace.LiveTraces
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a connection's frees stand: quiche's, which ends once its close is out, and the release the endpoint asks for. */
private sealed interface Freeing {
    data object Live : Freeing

    /** The endpoint asked for the release with quiche still holding the connection. */
    class Requested(
        val then: Runnable,
    ) : Freeing

    /** quiche freed the connection, its qlog and key log with it; the infos and the edge's frees wait for the release. */
    data object QuicheFreed : Freeing

    /** The endpoint asked for the release after quiche freed the connection. */
    class QuicheFreedRequested(
        val then: Runnable,
    ) : Freeing

    data object Freed : Freeing
}

/** Whether a release was asked for and the connection is not yet freed. */
internal enum class ReleaseAsk { No, Yes }

/**
 * Frees quiche's memory: the only file that frees a connection or its infos, and the one place its [sink] hears quiche
 * let go of it. quiche goes as soon as the close is out ([quicheDone]); the infos and the edge's frees once the endpoint
 * left and nobody is inside ([free]).
 */
@Published
internal class Release(
    private val q: QuicheConnRef,
    private val qlog: Qlog,
    private val sink: ConnSink,
    /** The endpoint's tally of connections not yet released: this one is counted in it from its making to its free. */
    private val ledger: ConnLedger,
) {
    private val state = AtomicReference<Freeing>(Freeing.Live)

    init {
        ledger.made()
    }

    /** Any thread: free the connection when nobody is inside, then run [then]. */
    fun request(then: Runnable) {
        while (true) {
            val was = state.load()
            val asked =
                when (was) {
                    is Freeing.Live -> Freeing.Requested(then)
                    is Freeing.QuicheFreed -> Freeing.QuicheFreedRequested(then)
                    is Freeing.Requested, is Freeing.QuicheFreedRequested, is Freeing.Freed -> return
                }
            if (state.compareAndSet(was, asked)) return
        }
    }

    fun asked(): ReleaseAsk =
        when (state.load()) {
            is Freeing.Requested, is Freeing.QuicheFreedRequested -> ReleaseAsk.Yes
            is Freeing.Live, is Freeing.QuicheFreed, is Freeing.Freed -> ReleaseAsk.No
        }

    /**
     * Inside, once the connection is over and its close out, so nothing hands quiche anything again: quiche frees the
     * connection, which writes its qlog and key log out whole, and the sink hears it once, whatever the free threw.
     */
    fun quicheDone() {
        while (true) {
            val was = state.load()
            val freed =
                when (was) {
                    is Freeing.Live -> Freeing.QuicheFreed
                    is Freeing.Requested -> Freeing.QuicheFreedRequested(was.then)
                    is Freeing.QuicheFreed, is Freeing.QuicheFreedRequested, is Freeing.Freed -> return
                }
            if (state.compareAndSet(was, freed)) break
        }
        try {
            freeQuiche()
        } finally {
            sink.released(qlog)
        }
    }

    /**
     * Whoever entered for good after [asked] answered yes: frees the connection, unless [quicheDone] did, and every info
     * its [paths] hold, then runs the edge's frees. A sockaddr the connection made is freed with its info; the edge frees
     * the ones it handed in. The sink hears [ConnSink.released] once, whatever a free threw.
     */
    fun free(paths: Paths) {
        when (val was = state.load()) {
            is Freeing.Requested -> {
                if (!state.compareAndSet(was, Freeing.Freed)) return
                try {
                    freeQuiche()
                    freeRest(paths, was.then)
                } finally {
                    sink.released(qlog)
                    ledger.released()
                }
            }
            is Freeing.QuicheFreedRequested ->
                if (state.compareAndSet(was, Freeing.Freed)) {
                    try {
                        freeRest(paths, was.then)
                    } finally {
                        ledger.released()
                    }
                }
            is Freeing.Live, is Freeing.QuicheFreed, is Freeing.Freed -> Unit
        }
    }

    private fun freeQuiche() {
        try {
            qlog.closed()
        } finally {
            q.api.connFree(q.handle)
        }
    }

    private fun freeRest(
        paths: Paths,
        then: Runnable,
    ) {
        when (paths) {
            is Paths.Client -> paths.paths.made { local -> q.freeInfo(local.recvInfo, local.made) }
            is Paths.Server -> paths.paths.made { info, made -> q.freeInfo(info, made) }
        }
        q.api.sendInfoFree(paths.sendInfo())
        then.run()
    }
}

/** Frees a receive info and, when the connection made it, its sockaddr: the edge frees the ones it handed in. */
internal fun QuicheConnRef.freeInfo(
    info: QuicheRecvInfo,
    made: Made,
) {
    api.recvInfoFree(info)
    when (made) {
        is Made.Here -> made.sockAddr.free()
        is Made.ByEdge -> Unit
    }
}

/** Frees a client connection no [Release] was ever made for: its connect failed before the connection was built. */
internal fun QuicheConnRef.freeUnbuilt() = api.connFree(handle)

/** How far [composedAround] got. */
internal enum class Composed { Partly, Whole }

/** Composes a connection around [first] with [compose]; if that does not return, [first]'s infos are freed here and [qlog]'s record is settled. */
internal inline fun QuicheConnRef.composedAround(
    first: SinglePath,
    qlog: Qlog,
    compose: (SinglePath) -> Conn,
): Conn {
    var step = Composed.Partly
    try {
        return compose(first).also { step = Composed.Whole }
    } finally {
        when (step) {
            Composed.Partly -> {
                api.recvInfoFree(first.recvInfo)
                api.sendInfoFree(first.sendInfo)
                qlog.closed()
                if (qlog.isGathered()) LiveTraces.qlogEnded()
            }
            Composed.Whole -> Unit
        }
    }
}
