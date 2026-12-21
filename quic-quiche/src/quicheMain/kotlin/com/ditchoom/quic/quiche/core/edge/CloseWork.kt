package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.sansio.CloseAsker

/** The close point of a close with [error], inside the connection. */
internal class CloseWork(
    private val error: QuicError,
) : ConnWork() {
    override fun run(inside: Inside) = inside.close(error)

    override fun gone(end: ConnEnd) = Unit
}

/** The close point of the close [choice] asks for, inside the connection. */
internal class ChosenCloseWork(
    private val choice: CloseChoice,
    private val by: CloseAsker = CloseAsker.App,
) : ConnWork() {
    override fun run(inside: Inside) = inside.close(choice, by)

    override fun gone(end: ConnEnd) = Unit
}

/** The close point of a NO_ERROR close as the connection's configured close linger asks for it, inside the connection. */
internal class ConfiguredCloseWork(
    private val by: CloseAsker,
) : ConnWork() {
    override fun run(inside: Inside) = inside.closeAsConfigured(by)

    override fun gone(end: ConnEnd) = Unit
}
