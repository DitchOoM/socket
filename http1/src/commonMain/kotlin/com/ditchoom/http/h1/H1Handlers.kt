package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.RequestEvents
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The [Requests] of a server that runs an app's handler for each request. An [H1Server] given one tells [watch] what it refused and what a
 * handler threw, sends `100 Continue` only when a handler wants the content ([H1Server.contentWanted]), and expects to hear when each
 * handler returned ([H1Server.handlerReturned]).
 */
@InternalHttpApi
@ExperimentalHttpApi
public interface H1Handlers : Requests {
    public val watch: HttpWatch

    /** Whether bytes that were written still wait for the client to take them: such a connection is not idle, and not cut as one. */
    public fun outputWaits(): Boolean
}

/** What a server that runs handlers holds a connection to. */
@InternalHttpApi
@ExperimentalHttpApi
public object H1Serving {
    /** The length of a response's content is not known: it goes out chunked. */
    public const val LENGTH_UNKNOWN: Long = -1L

    /** The most that is read of request content a handler left unread, so that the connection can go on: 256 KiB, as Go's net/http does. */
    public const val LEFT_BYTES: Long = 256L * 1024

    /**
     * The most a client may send behind a request that may switch protocols before that is answered: it is held unread, so a client that sends
     * more is cut.
     */
    public const val AHEAD_BYTES: Int = 64 * 1024

    /** For how long content a handler left is read at most: nginx's `lingering_time`. */
    public val LEFT_FOR: Duration = 30.seconds
}

/** The events of a request whose handler waits for its response to be written, which can be long before the request's content ended. */
@InternalHttpApi
@ExperimentalHttpApi
public interface H1AnswerEvents : RequestEvents {
    /** The response was written whole, on the lane. [ended] follows, at once or when the content ended. */
    public fun answerWritten()
}

/** Whether an [H1Server] still answers the requests it has read. */
@InternalHttpApi
@ExperimentalHttpApi
public sealed interface H1Standing {
    public object Answering : H1Standing

    /** The connection ended, or closes after the response being written. */
    public object Over : H1Standing
}

/** What became of an interim head given to [H1Server.interim]. */
@InternalHttpApi
@ExperimentalHttpApi
public enum class H1InterimAnswer {
    Taken,

    /** Another one waits to be written: ask again at the next flush. */
    Busy,

    /** The exchange has its response, or is over. */
    Gone,

    /** The connection writes no more. */
    Closed,

    /** It is no status of an interim head, or it is 101. */
    WrongStatus,
}
