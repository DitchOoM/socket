package app

import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicListener

class Holder(
    private val listener: QuicListener,
) {
    var next: QuicAccept? = null

    suspend fun run(block: suspend QuicListener.() -> Unit) = listener.block()
}

fun QuicListener.port() = port

fun other(a: QuicAccept) = if (a is QuicAccept.Accepted) a.connection else QuicListener.Companion

val already: List<QuicListener<QuicConnection>> = emptyList()

class Cache : QuicSessionCache {
    override fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

    override fun keep(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) = Unit

    override suspend fun restore(server: QuicSessionKey, ticket: QuicSessionTicket) = Unit

    fun take(count: Int) = count
}

val loadedBy = QuicListener::class.java.classLoader
