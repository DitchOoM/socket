@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicLinkedStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide

/** A [BidiStream] as the public [QuicStream]: its two directions. */
internal class CoreBidiStream(
    override val send: CoreSendStream,
    override val receive: CoreReceiveStream,
) : QuicStream,
    QuicLinkedStream,
    CoreIncoming {
    override val id: QuicStreamId get() = send.id

    /** Both directions become the link's, or neither: one that was used before, or was ended meanwhile, refuses it. */
    override suspend fun <R> onLink(block: suspend (ByteLink) -> R): R {
        val linked = receive.link()
        if (!send.takenByLink()) {
            receive.unlink(linked)
            raise(Raised.LinkAfterUse(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
        }
        return linked.run(block)
    }

    /** Open while either direction is. */
    fun plainState(): PlainState =
        receive.linked({ it.plainState() }) {
            if (send.plainState() == PlainState.Open || receive.readState() == PlainState.Open) PlainState.Open else PlainState.Done
        }

    /** Its block ended: an open sending direction is reset, a receiving one not read to its end is stopped. */
    fun cut() {
        ofLink({ return cutLeft(it) }) {
            send.cut()
            receive.complete()
        }
    }

    /** The block that owned this stream returned. */
    suspend fun complete() {
        ofLink({ return if (it.plainState() == PlainState.Open) cutLeft(it) else Unit }) {
            send.complete()
            receive.complete()
        }
    }

    /** What the block left open of a link's stream is cut; a link that never comes to be leaves it completed. */
    private fun cutLeft(linked: LinkedStream) =
        linked.cut(send.codes.writeCut, send.codes.leftUnread) {
            send.finishOwed()
            receive.complete()
        }

    /** The block that owned this stream was cancelled: our direction is reset once what it wrote is acknowledged, theirs stopped now. */
    fun abandonAfterAcked(code: QuicAppErrorCode) {
        ofLink({ return it.cut(code, code) { abandonAfterAcked(code) } }) {
            receive.stop(code)
            send.resetAfterAcked(code)
        }
    }

    /** The block that owned this stream threw: both directions are abandoned with [code]. */
    fun abandon(code: QuicAppErrorCode) {
        ofLink({ return it.cut(code, code) { abandon(code) } }) {
            receive.stop(code)
            send.reset(code)
        }
    }

    /** The stream's owner ends it: through the link that has it, by [cut], or as its callers do, by [plain], which a link may overtake. */
    private inline fun ofLink(
        cut: (LinkedStream) -> Unit,
        plain: () -> Unit,
    ) {
        receive.linked({ return cut(it) }) { plain() }
        receive.linked({ cut(it) }) {}
    }
}

/** Its handler failed: every direction it has is abandoned with [code], what waits in them with it. */
internal fun CoreIncoming.handlerFailed(code: QuicAppErrorCode) =
    when (this) {
        is CoreBidiStream -> abandon(code)
        is CoreReceiveStream -> stop(code)
    }
