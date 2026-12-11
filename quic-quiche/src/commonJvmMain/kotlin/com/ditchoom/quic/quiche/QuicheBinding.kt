package com.ditchoom.quic.quiche

import com.ditchoom.quic.InternalQuicApi

/** How this process calls quiche. */
@InternalQuicApi
enum class QuicheBinding {
    Jni,
    Ffm,

    /** Either, under the recv_info guard (`QUICHE_RECV_INFO_GUARD`), which checks every call. */
    Guarded,
}

/** Loads quiche, as the first connect or serve does, and answers how it is called: what a benchmark reports it measured. */
@InternalQuicApi
fun loadedQuicheBinding(): QuicheBinding =
    when (loadQuicheApi()) {
        is JniQuicheApi -> QuicheBinding.Jni
        is RecvInfoGuardQuicheApi -> QuicheBinding.Guarded
        else -> QuicheBinding.Ffm
    }
