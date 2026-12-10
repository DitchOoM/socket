package com.ditchoom.api.proto

/** A channel a server holds for a peer that may still join it, carrying [In] and [Out]. */
interface ChannelOffer<In, Out> {
    /** Gives the joining peer a lane and runs [block] on it. */
    suspend fun <R> accept(block: suspend Duplex<Out, In>.() -> R): R

    /** Refuses the joining peer with HTTP [status]. */
    suspend fun reject(status: Int)
}
