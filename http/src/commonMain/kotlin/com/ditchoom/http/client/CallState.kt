package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Status
import com.ditchoom.outcome.Failure

/**
 * What a call is doing ([CallProgress.state]): [Queued], [InFlight] or [Ended]. These three are closed for good, so a `when` over them needs no
 * `else`. Under them it gets finer, as far as you want to look; a later version may add a finer case under [Queued], under [Ended] or under one of
 * the four of [InFlight].
 *
 * A call goes down this list, and back up when it follows a redirect or its request is sent again; it never leaves [Ended].
 */
@ExperimentalHttpApi
public sealed interface CallState {
    /** It waits for its turn: nothing of the request is on its way, and nobody dials for it. */
    public sealed interface Queued : CallState {
        /**
         * The application's own code has the call: its steps run, its content is encoded, or an interceptor of its [HttpOrigin] has it, before
         * the request, or after a try that failed: to answer in its place, or to wait and try again.
         */
        public object ForApp : Queued {
            override fun toString(): String = "Queued.ForApp"
        }

        /**
         * Every connection the pool may have is busy ([PoolLimits.maxConnections]), or the one it would share is asked for a sign of life first,
         * because its server has been silent.
         */
        public object ForConnection : Queued {
            override fun toString(): String = "Queued.ForConnection"
        }

        /**
         * It has its connection and no stream on it yet. HTTP/2 and HTTP/3 calls all pass here, mostly for far less than a millisecond, and stay
         * while as many run as the server allows at once. HTTP/1.1 never does: there the connection is the stream.
         */
        public object ForStream : Queued {
            override fun toString(): String = "Queued.ForStream"
        }
    }

    /** It is being worked on: a connection is made for it, or the server has it. */
    public sealed interface InFlight : CallState {
        /** A connection for it is being made. That counts as in flight, although the server has nothing of the request yet. */
        public sealed interface Connecting : InFlight {
            /** The name is looked up, the server dialled and the TLS handshake done: one step to the client. The dial may be another call's too. */
            public object Dialling : Connecting {
                override fun toString(): String = "InFlight.Connecting.Dialling"
            }
        }

        /** The request's content goes out, and no final head of an answer came. A request without content is [AwaitingResponse] at once. */
        public sealed interface Uploading : InFlight {
            /** Its bytes do, or wait for the server to take them or for the application to write them ([CallProgress.upload]). */
            public object Content : Uploading {
                override fun toString(): String = "InFlight.Uploading.Content"
            }
        }

        /** The request is out, and the server has not answered. */
        public sealed interface AwaitingResponse : InFlight {
            /** Its final head is waited for; an interim one (1xx) may have come. */
            public object Head : AwaitingResponse {
                override fun toString(): String = "InFlight.AwaitingResponse.Head"
            }
        }

        /** The final head came: its content comes in, or is being read by the application ([CallProgress.download]). */
        public sealed interface Downloading : InFlight {
            /** The request's content still goes out beside it: the server answers before it has everything. */
            public object WhileUploading : Downloading {
                override fun toString(): String = "InFlight.Downloading.WhileUploading"
            }

            /** Nothing more of the request goes out. */
            public object Content : Downloading {
                override fun toString(): String = "InFlight.Downloading.Content"
            }
        }
    }

    /** It is over. */
    public sealed interface Ended : CallState {
        /**
         * With an answer of [status], whatever that says: a 404 is an answer, and completes the call as a 200 does. A block may have left
         * some of its content unread. An answer an interceptor had of its own (a cache) has the status it named ([answered]); 200 in a call that is
         * answered as an `Outcome`, where it needs to name none.
         */
        public class Completed internal constructor(
            public val status: Status,
        ) : Ended {
            override fun toString(): String = "Ended.Completed(${status.code})"
        }

        /** Without an answer the application can use, for [why], which the call's result names too. */
        public class Failed internal constructor(
            public val why: Failure,
        ) : Ended {
            override fun toString(): String = "Ended.Failed($why)"
        }

        /** Its caller was cancelled, a `withTimeout` around the call or in its block too. */
        public object Cancelled : Ended {
            override fun toString(): String = "Ended.Cancelled"
        }

        /** The application's own code threw [error]: the block that read the answer or wrote the content, an interceptor, a step or an encoder. The caller gets it. */
        public class Threw internal constructor(
            public val error: Throwable,
        ) : Ended {
            override fun toString(): String = "Ended.Threw($error)"
        }
    }
}

/** The connection that carries a call ([CallProgress.connection]). */
@ExperimentalHttpApi
public sealed interface CallConnection {
    /** None has it now. */
    public object None : CallConnection {
        override fun toString(): String = "CallConnection.None"
    }

    /** It has one, which speaks [version]. */
    public sealed interface Carries : CallConnection {
        public val version: HttpVersion
    }

    /** The call waited for it to be made. */
    public class New internal constructor(
        override val version: HttpVersion,
    ) : Carries {
        override fun toString(): String = "CallConnection.New($version)"
    }

    /** It was there before the call asked: no dial, no handshake. */
    public class Reused internal constructor(
        override val version: HttpVersion,
    ) : Carries {
        override fun toString(): String = "CallConnection.Reused($version)"
    }
}
