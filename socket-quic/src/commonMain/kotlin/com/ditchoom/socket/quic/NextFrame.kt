package com.ditchoom.socket.quic

/**
 * What [QuicReceiveStream.receiveNext] answers: the next frame's value, in the stream's [ReceivedFrame], or the
 * [ScopedRead.NoData] that says why there is none.
 */
sealed interface NextFrame<out T>

/**
 * A stream's holder of the frame [QuicReceiveStream.receiveNext] answered last. A stream makes one and holds every frame
 * in it, so a frame costs no object; [value] is that frame's until [QuicReceiveStream.receiveDone].
 */
open class ReceivedFrame<out T> : NextFrame<T> {
    // Any value a decoder makes, null included; read only after a receive held one.
    private var held: Any? = null

    /** The value the receive's decoder made of the frame. */
    @Suppress("UNCHECKED_CAST")
    val value: T get() = held as T

    /** Holds [value], a frame's decoded value, and answers this holder as the holder of its decoder's values. */
    fun <V> holding(value: V): ReceivedFrame<V> {
        held = value
        @Suppress("UNCHECKED_CAST")
        return this as ReceivedFrame<V>
    }
}
