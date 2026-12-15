@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put

private fun ResolvedAddress.shown(): Shown = Shown(if (family == IpFamily.V6) "[$ip]" else ip)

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
    }
}
