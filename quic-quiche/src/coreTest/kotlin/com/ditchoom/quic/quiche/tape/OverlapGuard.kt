package com.ditchoom.quic.quiche.tape

/**
 * Says whether a second thread is inside a connection (or config) another thread is inside. A call enters with the handle it is on;
 * [enter] answers whether this call is the outermost one of its thread on that handle, and the call hands that answer back to [leave].
 */
internal interface OverlapGuard {
    fun enter(
        key: Long,
        op: String,
    ): Boolean

    fun leave(
        key: Long,
        owned: Boolean,
    )
}
