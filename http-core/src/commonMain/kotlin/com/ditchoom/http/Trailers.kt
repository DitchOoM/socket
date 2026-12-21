package com.ditchoom.http

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/**
 * The trailing field section of a message (RFC 9110 §6.5), as a message answers it once asked: never null, and each case says
 * why there are none. HTTP/2 and HTTP/3 return it from `trailers()` on a received request or response.
 */
@ExperimentalHttpApi
public sealed interface Trailers {
    /** The content has not been read to its end, so the trailers have not arrived. */
    public object NotReached : Trailers {
        override fun toString(): String = "NotReached"
    }

    /** The message ended with the last of its content and carried no trailing section. */
    public object None : Trailers {
        override fun toString(): String = "None"
    }

    /** The message ended with a trailing section, [fields]: valid until the message's own handle is closed. */
    @Value
    public class Received(
        public val fields: Fields,
    ) : Trailers
}
