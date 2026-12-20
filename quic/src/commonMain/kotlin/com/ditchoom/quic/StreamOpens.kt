package com.ditchoom.quic

import com.ditchoom.io.StreamOpen

/** The stream, or what [onNotOpened] makes of why there is none; [onNotOpened] may leave instead. */
inline fun <R, S : R> StreamOpen<S>.getOrElse(onNotOpened: (StreamOpen.NotOpened) -> R): R =
    when (this) {
        is StreamOpen.Opened -> stream
        is StreamOpen.NotOpened -> onNotOpened(this)
    }
