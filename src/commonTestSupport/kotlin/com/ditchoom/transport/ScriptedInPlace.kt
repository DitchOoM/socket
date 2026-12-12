package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InPlaceReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** A link that keeps its bytes in pieces of its own, of which a read gets the first, joined to those after it when it needs more. */
@OptIn(InternalSocketApi::class)
internal class ScriptedInPlace(
    override val mostBytes: ByteCount = (1 shl 16).bytes,
) : InPlaceReads<Any>() {
    private val arrived = MutableStateFlow(0)
    private val ended = MutableStateFlow<Any>(Short)
    private var wire = ""
    private var kept = 0
    private var lentAt = 0
    private var broken = 0
    val unreadables: Int get() = broken

    fun arrive(text: String) {
        wire += text
        arrived.value = wire.length
    }

    fun finish(end: End = End.PeerFinished) {
        ended.value = end
        arrived.value = -1 - wire.length
    }

    fun weEnd(end: End.ByUs) {
        weEnded(end)
        finish(end)
    }

    private val waiting: Int get() = wire.length - kept

    override suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): Any {
        val came = withTimeoutOrNull(wait) { arrived.first { it < 0 || it - kept >= atLeast } }
        return when {
            ended.value is End.ByUs -> ended.value
            waiting >= atLeast -> bytesOf(wire.substring(kept))
            came == null -> DeadlinePassed(0)
            waiting > 0 -> Short
            else -> ended.value
        }.also { if (it is ReadBuffer) lentAt = it.position() }
    }

    override fun settle(asked: Any): Any = asked

    override fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    ) {
        kept += bytes.position() - lentAt
    }

    override fun unreadable() {
        broken++
    }
}
