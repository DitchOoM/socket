package com.ditchoom.socket.quic

/**
 * What [QuicReceiveStream.receiveNext] answers: the next frame's value, as a [ReceivedFrame], or the [ScopedRead.NoData]
 * that says why there is none.
 */
sealed interface NextFrame<out T>

/** The frame [QuicReceiveStream.receiveNext] answered: [value] is what its decoder made of it, valid until [QuicReceiveStream.receiveDone]. */
interface ReceivedFrame<out T> : NextFrame<T> {
    val value: T
}

/**
 * A stream's one [ReceivedFrame], holding each frame a receive decodes in turn: a stream makes one, so a frame costs no
 * object.
 */
open class FrameSlot : ReceivedFrame<Any?> {
    // Any value a decoder makes, null included; read only after a receive held one.
    private var held: Any? = null

    final override val value: Any? get() = held

    /** Holds [value], a frame's decoded value, and answers this slot as the frame of its decoder's values. */
    fun <T> holding(value: T): ReceivedFrame<T> {
        held = value
        @Suppress("UNCHECKED_CAST")
        return this as ReceivedFrame<T>
    }
}
