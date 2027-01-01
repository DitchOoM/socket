package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.inNativeMemory
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.TrustedRoots

/**
 * The part of a client's check of its server that BoringSSL makes in the handshake, before this side's next flight: a server it refuses never sees
 * the client's certificate. What is left is asked after the handshake ([verifyServerAfterHandshake]). Equal for equal checks, which share a config.
 */
internal sealed interface CheckInHandshake {
    /** Nothing: the server is judged after the handshake, or not at all. */
    data object None : CheckInHandshake

    /** The chain by [roots], then the name as [hostname] says, then the [pins] by the path that was checked. */
    data class Chain(
        val roots: TrustedRoots,
        val hostname: HostnameCheck,
        val pins: KeyPins,
    ) : CheckInHandshake

    /** The key of the server's own certificate alone. */
    data class OwnKey(
        val pins: KeyPins.AnyOf,
    ) : CheckInHandshake
}

@OptIn(InsecureTlsApi::class)
internal fun checkInHandshake(options: QuicClientOptions): CheckInHandshake =
    when (val check = options.certificateCheck) {
        is CertificateCheck.Required ->
            when (platformChainTrust(options)) {
                is PlatformChainTrust.InHandshake -> CheckInHandshake.Chain(check.roots, check.hostname, check.pins)
                is PlatformChainTrust.AfterHandshake -> CheckInHandshake.None
            }
        is CertificateCheck.PinnedKey -> CheckInHandshake.OwnKey(check.pins)
        is CertificateCheck.ShortLivedCertificate,
        is CertificateCheck.VerifiersOnly,
        CertificateCheck.Skipped,
        -> CheckInHandshake.None
    }

/** Gives [config], whose `verify_peer` is on for it, the whole of [check]; a part that cannot be given refuses the connect. */
@OptIn(InsecureTlsApi::class)
internal fun giveCheck(
    api: QuicheApi,
    config: QuicheConfig,
    check: CheckInHandshake,
    factory: BufferFactory,
) {
    when (check) {
        CheckInHandshake.None -> Unit
        is CheckInHandshake.Chain -> {
            giveRoots(api, config, check.roots, factory)
            when (check.hostname) {
                HostnameCheck.Required -> Unit
                HostnameCheck.Skipped -> api.configSkipServerName(config)
            }
            when (val pins = check.pins) {
                KeyPins.None -> Unit
                is KeyPins.AnyOf -> pin(api, config, pins, ownCertificateAlone = false, factory)
            }
        }
        is CheckInHandshake.OwnKey -> pin(api, config, check.pins, ownCertificateAlone = true, factory)
    }
}

/** Loads what a peer's chain may lead to. A config starts with nothing, so [roots] are all it trusts. */
internal fun giveRoots(
    api: QuicheApi,
    config: QuicheConfig,
    roots: TrustedRoots,
    factory: BufferFactory,
) {
    when (roots) {
        is TrustedRoots.Only -> Unit
        is TrustedRoots.System, is TrustedRoots.SystemAnd ->
            when (val system = systemTrust) {
                is SystemTrust.Roots -> system.load(api, config, factory)
                is SystemTrust.Judge -> Unit
            }
    }
    val own = namedAnchors(roots)
    if (own.isNotEmpty()) loadNamedAnchors(api, config, own, factory)
}

/** The authorities an app named, [pems]. One that BoringSSL cannot read, though it was an authority when the roots were made, is refused. */
internal fun loadNamedAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    factory: BufferFactory,
) {
    val fault =
        pems
            .joinToString(
                "\n",
            ).toReadBuffer()
            .inNativeMemory(factory) { pem, length -> api.configTrustOwnRoots(config, pem, length) }
    if (fault != 0) refuse(QuicRefusal.Option.Trust.RootsNotRead)
}

/** quiche took none of [pins], which are one at least and whole hashes: a defect in how they were handed over. */
internal class PinsNotTaken(
    val pins: KeyPins.AnyOf,
) : IllegalStateException()

private fun pin(
    api: QuicheApi,
    config: QuicheConfig,
    pins: KeyPins.AnyOf,
    ownCertificateAlone: Boolean,
    factory: BufferFactory,
) {
    val hashes = BufferFactory.managed().allocate((pins.pins.size * SHA256_DIGEST_BYTES).bytes)
    for (pin in pins.pins) hashes.write(pin.digest())
    hashes.resetForRead()
    val pinned = hashes.inNativeMemory(factory) { at, _ -> api.configPinPeerKeys(config, at, pins.pins.size, ownCertificateAlone) }
    if (!pinned) throw PinsNotTaken(pins)
}
