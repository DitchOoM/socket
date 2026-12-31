package app

import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import kotlin.test.fail

/**
 * ```kotlin
 * session.acceptEach { stream ->
 *     stream.stop()
 * }
 * ```
 * The words StreamOpen<S> and (arrival as Arrival.Confirmed).stream stay in the prose.
 */
class Relay(
    private val inner: BidiStreams<QuicStream>,
) : BidiStreams<QuicStream> {
    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> = Outcome.ok(first)

    suspend fun pair(): Outcome<Pair<Int, List<Int>>, StreamNotOpened> = Outcome.ok(1 to listOf(2))
}

suspend fun served(connection: QuicConnection) {
    connection.acceptEach { stream ->
        stream.readEach { stream.write(this) }
    }
    connection.acceptUniEach { heard(it.readAll()) }
    connection.acceptEach { a -> use(a) }
    val text = "(it as Arrival.Confirmed).stream"
}

suspend fun opened(connection: QuicConnection) {
    val a = connection.open().getOrElse { fail("no stream: $it") }
    val b = connection.open().getOrElse { throw AssertionError("no stream: $it") }.send
    val c = openUni().getOrElse { fail("no stream opened") }
    when (val d = connection.open()) {
        is StreamOpen.Opened -> use(d.stream)
        is StreamNotOpened -> Unit
    }
}
