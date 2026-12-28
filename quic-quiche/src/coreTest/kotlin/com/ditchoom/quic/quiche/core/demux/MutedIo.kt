@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal enum class Muting { Speaking, Muted }

/** Sends while speaking; once muted, takes every datagram and sends none: a server that goes without a word. */
internal class MutedIo(
    private val real: EndpointLinks,
    private val muted: AtomicReference<Muting>,
) : EndpointLinks by real {
    override fun send(batch: SendBatch): BatchSent =
        when (muted.load()) {
            Muting.Speaking -> real.send(batch)
            Muting.Muted -> BatchSent.All
        }
}
