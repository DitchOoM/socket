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
        is ConnectPhase.Handshake -> group(name, Shown("Handshake")) { put("took", phase.took) }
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

/** The name of the leaf for a fact line, with its group and never its text: `Connect/Refused`. `Connect` alone is a leaf of [TransportFailure.Timeout] and a group. */
private fun TransportFailure.leafName(): String = "${groupName()}/${this::class.simpleName}"

private fun TransportFailure.groupName(): String =
    when (this) {
        is TransportFailure.Closed -> "Closed"
        is TransportFailure.Connect -> "Connect"
        is TransportFailure.Listen -> "Listen"
        is TransportFailure.UnknownHost -> "UnknownHost"
        is TransportFailure.Timeout -> "Timeout"
        is TransportFailure.Resource -> "Resource"
        is TransportFailure.Tls -> "Tls"
        is TransportFailure.Io -> "Io"
    }

/** [failure] by its leaf; the platform's own words for a case we do not classify are a [Foreign]. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    failure: TransportFailure,
) {
    when (failure) {
        is TransportFailure.Connect.Unclassified ->
            group(name, Shown(failure.leafName())) {
                put("raw", failure.platform)
            }
        is TransportFailure.Connect.NotAllowed -> group(name, Shown(failure.leafName())) { put("why", failure.why) }
        is TransportFailure.Connect.NoAllowedNetwork -> group(name, Shown(failure.leafName())) { put("why", Shown(failure.why.name)) }
        else -> put(name, Shown(failure.leafName()))
    }
}

/** What the platform said beyond a leaf, when it said something: its words, and what it threw, are a [Foreign]; a number is shown. */
internal fun FactWriter.put(
    name: String,
    platform: PlatformDetail,
) {
    when (platform) {
        PlatformDetail.None -> Unit
        is PlatformDetail.Text -> put(name, Foreign(platform.text))
        is PlatformDetail.Code -> put(name, Shown(platform.code.toString()))
        is PlatformDetail.Thrown -> put(name, Foreign(platform.cause.toString()))
    }
}

/** Why a [DialCheck] refused an address, by its leaf; a caller's own words, and what a check threw, are a [Foreign]. */
@InternalSocketApi
fun FactWriter.put(
    name: String,
    refusal: DialRefusal,
) {
    when (refusal) {
        is DialRefusal.NotPublic -> put(name, Shown("NotPublic(${refusal.kind})"))
        DialRefusal.CloudInternal -> put(name, Shown("CloudInternal"))
        is DialRefusal.TranslationUnknown -> put(name, Shown("TranslationUnknown"))
        is DialRefusal.Stated -> group(name, Shown("Stated")) { put("raw", Foreign(refusal.text)) }
        is DialRefusal.CheckThrew -> group(name, Shown("CheckThrew")) { put("raw", Foreign(refusal.thrown.toString())) }
    }
}

/**
 * What a [TransportFailure] says in typed parts: its leaf, the host, port and deadline it names. Its message
 * is the line's to show or hide; nothing here reads it.
 */
internal fun TransportFailure.describeTo(out: FactWriter) {
    out.put("failure", Shown(leafName()))
    when (this) {
        is TransportFailure.Connect.Refused -> {
            out.put("dialed", Shown(dialed.toString()))
            out.put("platformError", platform)
        }
        is TransportFailure.Connect.NotAllowed -> {
            out.put("dialed", Shown(dialed.toString()))
            out.put("why", why)
        }
        is TransportFailure.Connect.NoAllowedNetwork -> {
            out.put("dialed", Shown(dialed.toString()))
            out.put("why", Shown(why.name))
        }
        is TransportFailure.Connect -> out.put("dialed", Shown(dialed.toString()))
        is TransportFailure.UnknownHost -> out.put("host", Shown(name.ascii))
        is TransportFailure.Timeout.Connect -> {
            out.put("dialed", Shown(dialed.toString()))
            out.put("deadline", deadline)
        }
        is TransportFailure.Timeout.CheckingAddress -> {
            out.put("dialed", Shown(dialed.toString()))
            out.put("deadline", deadline)
        }
        is TransportFailure.Timeout.Read -> out.put("readDeadline", deadline)
        is TransportFailure.Timeout.Write -> {
            out.put("writeDeadline", deadline)
            out.put("bytesTaken", bytesTaken)
        }
        is IoFault.Unmapped -> {
            out.put("site", Shown(site.phrase))
            out.put("code", Shown(code.toString()))
            out.put("platform", platform)
        }
        is IoFault.CallRejected -> {
            out.put("operation", Shown(operation.phrase))
            out.put("code", Shown(code.toString()))
            out.put("platform", platform)
        }
        is TransportFailure.Listen.AddressInUse -> out.put("port", Shown(port.toString()))
        is TransportFailure.Listen.PermissionDenied -> out.put("port", Shown(port.toString()))
        is TransportFailure.Tls.NoApplicationProtocol -> out.put("offered", Shown(offered.toString()))
        else -> Unit
    }
}

/** What the platform said beyond a case, as a fact: its words are a [Foreign]. */
internal fun FactWriter.platform(platform: PlatformDetail) = put("platform", platform)
