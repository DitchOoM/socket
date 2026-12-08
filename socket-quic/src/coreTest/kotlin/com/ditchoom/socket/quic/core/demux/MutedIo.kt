@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal enum class Muting { Speaking, Muted }

/** Sends while speaking; once muted, takes every datagram and sends none: a server that goes without a word. */
internal class MutedIo(
    private val real: DatagramBatchIo,
    private val muted: AtomicReference<Muting>,
) : DatagramBatchIo by real {
    override fun send(batch: SendBatch): SendBatchResult =
        when (muted.load()) {
            Muting.Speaking -> real.send(batch)
            Muting.Muted -> SendBatchResult.AllTaken
        }
}
