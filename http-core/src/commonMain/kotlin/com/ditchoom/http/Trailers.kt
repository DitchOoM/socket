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
    public data object NotReached : Trailers

    /** The message ended with the last of its content and carried no trailing section. */
    public data object None : Trailers

    /** The message ended with a trailing section, [fields]: valid until the message's own handle is closed. */
    @Value
    public class Received(
        public val fields: Fields,
    ) : Trailers
}
