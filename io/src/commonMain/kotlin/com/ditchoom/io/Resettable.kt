package com.ditchoom.io

/**
 * A stream half that resets with an application code, which the peer sees as `End.PeerReset(code)`. Not a stream of its own:
 * it mixes onto whichever direction the stream has.
 */
@SubclassOptInRequired(InternalIoApi::class)
interface Resettable {
    /** Aborts the stream with [errorCode]. Idempotent; reads and writes then fail as after a close. */
    suspend fun reset(errorCode: Long)
}
