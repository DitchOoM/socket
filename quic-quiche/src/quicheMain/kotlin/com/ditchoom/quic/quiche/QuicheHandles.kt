package com.ditchoom.quic.quiche

import kotlin.jvm.JvmInline

// Type-safe wrappers for opaque quiche C pointers.
// Erased to Long at runtime (zero overhead) but prevent mixing
// incompatible handles at compile time — passing a QuicheConfig where
// a QuicheConn is expected is a compile error, not a segfault.

/** Opaque handle to a `quiche_config*`. */
@JvmInline
internal value class QuicheConfig(
    val handle: Long,
) {
    init {
        require(handle != 0L) { "QuicheConfig handle must not be null" }
    }
}

/** Opaque handle to a `quiche_conn*`. */
@JvmInline
internal value class QuicheConn(
    val handle: Long,
) {
    init {
        require(handle != 0L) { "QuicheConn handle must not be null" }
    }
}

/** What `quiche_accept` answered: a connection, or NULL when quiche could not build one from the Initial and the config. */
internal sealed interface QuicheAccept {
    class Made(
        val conn: QuicheConn,
    ) : QuicheAccept

    data object Refused : QuicheAccept

    companion object {
        /** The answer for the handle `quiche_accept` returned, 0 for NULL. */
        fun of(handle: Long): QuicheAccept = if (handle == 0L) Refused else Made(QuicheConn(handle))
    }
}

/** Opaque handle to a `quiche_recv_info*` struct. */
@JvmInline
internal value class QuicheRecvInfo(
    val handle: Long,
) {
    init {
        require(handle != 0L) { "QuicheRecvInfo handle must not be null" }
    }
}

/** Opaque handle to a `quiche_send_info*` struct. */
@JvmInline
internal value class QuicheSendInfo(
    val handle: Long,
) {
    init {
        require(handle != 0L) { "QuicheSendInfo handle must not be null" }
    }
}

/** Opaque handle to a `quiche_stream_iter*`. 0 = no readable/writable streams. */
@JvmInline
internal value class QuicheStreamIter(
    val handle: Long,
) {
    val isExhausted: Boolean get() = handle == 0L
}
