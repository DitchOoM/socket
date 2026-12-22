package com.ditchoom.api.proto

/** Keeps a lane's own receiver the only implicit one inside a lane block. */
@DslMarker
annotation class LaneDsl

/** How much of a lane a read may still take. */
@LaneDsl
interface LentBytes {
    /** The bytes this read may still take from the lane. */
    fun remaining(): Int
}

/** A lane that sends [Out] and receives [In]. */
@LaneDsl
interface Duplex<in Out, out In> {
    /** Offers [value], waiting for the lane's room. */
    suspend fun send(value: Out): SendResult

    /** Offers [value] without waiting for the lane's room. */
    fun trySend(value: Out): TrySendResult

    /** Runs [each] on every message until the lane ends. */
    suspend fun receiveEach(each: (In) -> Unit): End

    /** Runs [block] with the bytes this read may take. */
    suspend fun <R> read(block: LentBytes.() -> R): R

    /** Closes the sending side of the lane. */
    suspend fun finish(): SendResult
}

/** A lane that only receives [In]. */
@LaneDsl
interface ReceiveOnly<out In> {
    /** Runs [each] on every message until the lane ends. */
    suspend fun receiveEach(each: (In) -> Unit): End

    /** Runs [block] with the bytes this read may take. */
    suspend fun <R> read(block: LentBytes.() -> R): R
}
