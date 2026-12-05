package com.ditchoom.socket.quic

/** Whether a send leaves this direction open for more, or ends it with our FIN after its bytes. */
sealed interface SendEnd {
    /** More may be sent after these bytes. */
    data object More : SendEnd

    /** These are the last bytes: our FIN follows them, in their packet when they fit one. */
    data object Finish : SendEnd
}
