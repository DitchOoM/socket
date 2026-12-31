package app

import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener

class Holder(
    private val listener: QuicListener<QuicConnection>,
) {
    var next: QuicAccept<QuicConnection>? = null

    suspend fun run(block: suspend QuicListener<QuicConnection>.() -> Unit) = listener.block()
}

fun QuicListener<QuicConnection>.port() = port

fun other(a: QuicAccept<QuicConnection>) = if (a is QuicAccept.Accepted) a.connection else QuicListener.Companion

val already: List<QuicListener<QuicConnection>> = emptyList()

class Cache : QuicSessionCache {
    override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

    override suspend fun keep(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) = Unit

    override suspend fun restore(server: QuicSessionKey, ticket: QuicSessionTicket) = Unit

    fun take(count: Int) = count
}

val loadedBy = QuicListener::class.java.classLoader
