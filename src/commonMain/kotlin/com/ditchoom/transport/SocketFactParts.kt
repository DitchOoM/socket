@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put
import com.ditchoom.transport.tls.Tls

private fun IpAddress.shown(): Shown = Shown(if (family == IpFamily.V6) "[$this]" else toString())

/** [kind] by its case; a host and an address we dial are shown. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    kind: PhaseKind,
) {
    when (kind) {
        is PhaseKind.Resolve -> group(name, Shown("Resolve")) { put("host", Shown(kind.host)) }
        is PhaseKind.Attempt ->
            group(name, Shown("Attempt")) {
                put("address", kind.address.shown())
                put("port", kind.port)
            }
        PhaseKind.Tls -> put(name, Shown("Tls"))
    }
}

/** [result] by its case; a lost attempt names its failure. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    result: AttemptResult,
) {
    when (result) {
        AttemptResult.Won -> put(name, Shown("Won"))
        AttemptResult.Cancelled -> put(name, Shown("Cancelled"))
        is AttemptResult.Lost -> group(name, Shown("Lost")) { put("failure", result.failure) }
    }
}

/** [phase] by its case, the time it took and what it settled. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    phase: ConnectPhase,
) {
    when (phase) {
        is ConnectPhase.Resolve ->
            group(name, Shown("Resolve")) {
                put("host", Shown(phase.host))
                put("addresses", phase.addresses.size)
                put("took", phase.took)
            }
        is ConnectPhase.Attempt ->
            group(name, Shown("Attempt")) {
                put("address", phase.address.shown())
                put("port", phase.port)
                put("result", phase.result)
                put("took", phase.took)
            }
        is ConnectPhase.Tls ->
            group(name, Shown("Tls")) {
                put("negotiated", phase.negotiated)
                put("took", phase.took)
            }
        is ConnectPhase.QuicHandshake -> group(name, Shown("QuicHandshake")) { put("took", phase.took) }
    }
}

/** [timing] as the time it took in all and each phase that ran. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    timing: ConnectTiming,
) {
    group(name, Shown("Timing")) {
        put("total", timing.total)
        for (phase in timing.phases) put("", phase)
    }
}

/** [tls] as its protocol, version and resumption: protocol names are the app's offer, shown. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    tls: Tls,
) {
    when (tls) {
        Tls.None -> put(name, Shown("None"))
        is Tls.Negotiated ->
            group(name, Shown("Negotiated")) {
                put("alpn", Shown(tls.alpn.toString()))
                put("version", Shown(tls.version.toString()))
                put("resumption", Shown(tls.resumption.toString()))
            }
    }
}

/** [totals] as the bytes each way. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    totals: LinkTotals,
) {
    group(name, Shown("Totals")) {
        put("in", totals.bytesIn)
        put("out", totals.bytesOut)
        if (totals.peakUnsent.inWholeBytes > 0) put("peakUnsent", totals.peakUnsent)
    }
}

/** [reason] by its case; the platform's own words for a case we do not classify are a [Foreign]. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    reason: ConnectionFailureReason,
) {
    when (reason) {
        is ConnectionFailureReason.Unknown -> group(name, Shown("Unknown")) { put("raw", Foreign(reason.raw)) }
        else -> put(name, Shown(reason.toString()))
    }
}

/**
 * What a [SocketException] says in typed parts: the reason it carries, the host, port and deadline it names. Its message
 * is the line's to show or hide; nothing here reads it.
 */
internal fun SocketException.describeTo(out: FactWriter) {
    if (this is ConnectionFailure) out.put("reason", reason)
    when (this) {
        is SocketConnectionException.Refused -> {
            out.put("dialed", Shown(dialed.toString()))
            if (platform is PlatformDetail.Text) out.put("platformError", Foreign(platform.text))
        }
        is SocketConnectionException -> out.put("dialed", Shown(dialed.toString()))
        is SocketUnknownHostException -> out.put("host", Shown(name.ascii))
        is SocketTimeoutException -> {
            when (val timeout = context) {
                is TimeoutContext.Connect -> {
                    out.put("dialed", Shown(timeout.dialed.toString()))
                    out.put("deadline", timeout.deadline)
                }
                is TimeoutContext.Read -> out.put("readDeadline", timeout.deadline)
                is TimeoutContext.Write -> out.put("writeDeadline", timeout.deadline)
                is TimeoutContext.StreamOpen -> out.put("streamOpenDeadline", timeout.deadline)
                is TimeoutContext.Platform -> if (timeout.detail is PlatformDetail.Text) out.put("platform", Foreign(timeout.detail.text))
            }
        }
        is NoApplicationProtocolException -> out.put("offered", Shown(offered.toString()))
        else -> Unit
    }
}
