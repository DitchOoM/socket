package app

import com.ditchoom.io.Arrival

suspend fun early(connection: QuicConnection) {
    connection.acceptEach { arrival ->
        when (arrival) {
            is Arrival.Confirmed -> use(arrival.stream)
            is Arrival.Early -> use(arrival.acceptReplay(ReplaySafe.Idempotent))
        }
    }
}

suspend fun session(session: WebTransportSession) {
    assertIs<End.WeClosed>(session.close(reason = "done"))
}
