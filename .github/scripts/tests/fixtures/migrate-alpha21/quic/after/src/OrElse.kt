package app

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.openStream

suspend fun ask(connection: QuicConnection) = connection.openStream { id }.getOrElse { error("$it") }
