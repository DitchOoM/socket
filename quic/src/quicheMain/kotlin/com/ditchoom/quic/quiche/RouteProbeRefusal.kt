package com.ditchoom.quic.quiche

import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException

/** What refused a route probe's connect: udp's classified refusal, or something it did not classify. */
internal sealed interface ProbeRefusal {
    class Connect(
        val error: UdpConnectError,
        val thrown: Throwable,
    ) : ProbeRefusal

    class Other(
        val thrown: Throwable,
    ) : ProbeRefusal
}

/** The refusal this probe failure carries, read once at the udp boundary. */
@OptIn(InternalQuicApi::class)
internal fun RouteProbeFailure.ProbeRefused.refusal(): ProbeRefusal =
    when (val thrown = cause) {
        is UdpConnectException -> ProbeRefusal.Connect(thrown.error, thrown)
        else -> ProbeRefusal.Other(thrown)
    }
