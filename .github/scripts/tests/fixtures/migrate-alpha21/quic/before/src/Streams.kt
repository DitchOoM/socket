package app

import com.ditchoom.io.Arrival
import com.ditchoom.io.StreamOpen
import kotlin.test.assertIs

/**
 * ```kotlin
 * session.acceptEach { arrival ->
 *     val stream = (arrival as Arrival.Confirmed).stream
 *     stream.stop()
 * }
 * ```
 * The words StreamOpen<S> and (arrival as Arrival.Confirmed).stream stay in the prose.
 */
class Relay(
    private val inner: BidiStreams<QuicStream>,
) : BidiStreams<QuicStream> {
    override suspend fun open(wait: Deadline): StreamOpen<QuicStream> = StreamOpen.Opened(first)

    suspend fun pair(): StreamOpen<Pair<Int, List<Int>>> = StreamOpen.Opened(1 to listOf(2))
}

suspend fun served(connection: QuicConnection) {
    connection.acceptEach { arrival ->
        val stream = (arrival as Arrival.Confirmed).stream
        stream.readEach { stream.write(this) }
    }
    connection.acceptUniEach { heard((it as Arrival.Confirmed).stream.readAll()) }
    connection.acceptEach { a -> use(assertIs<Arrival.Confirmed<QuicStream>>(a).stream) }
    val text = "(it as Arrival.Confirmed).stream"
}

suspend fun opened(connection: QuicConnection) {
    val a = assertIs<StreamOpen.Opened<QuicStream>>(connection.open()).stream
    val b = (connection.open() as StreamOpen.Opened).stream.send
    val c = (openUni() as? StreamOpen.Opened)?.stream ?: fail("no stream opened")
    when (val d = connection.open()) {
        is StreamOpen.Opened -> use(d.stream)
        is StreamNotOpened -> Unit
    }
}
