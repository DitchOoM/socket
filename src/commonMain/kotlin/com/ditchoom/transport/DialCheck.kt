@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.kind
import com.ditchoom.address.untranslated
import com.ditchoom.io.LocalStall
import com.ditchoom.io.within
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.time.Duration

/**
 * Whether an address may be dialled ([TransportConfig.withDialCheck]): asked about the address a connect is about to dial, right before
 * it does, so a name that resolves to something else a moment later, and an IP literal no resolver sees, are both judged as what they
 * are. Asked again for every attempt of every connect.
 *
 * It runs on a worker thread, never on a connection's loop, and may block briefly (a list to read); several may run at once. A connect
 * that is cancelled or times out leaves a slow check behind and dials nothing. What it throws is a refusal ([DialRefusal.CheckThrew]).
 *
 * It does not suspend on purpose: an answer must not grow old before the dial it is about, and a name looked up here may resolve
 * differently from the address given.
 *
 * ```kotlin given="office: Collection<IpAddress>"
 * val officeOnly = DialCheck { dial ->
 *     if (dial.address.ip.untranslated() in office) DialAnswer.Allow else DialAnswer.Refuse(DialRefusal.Stated("not the office"))
 * }
 * ```
 *
 * On Android and Apple devices an allowed IPv6 address that the network's own NAT64 is found to translate (RFC 7050) is asked about
 * twice: as it is, and as the IPv4 address it reaches.
 */
fun interface DialCheck {
    /** Whether [dial]'s address may be dialled. */
    fun check(dial: DialCandidate): DialAnswer

    companion object {
        /** Every address may be dialled, and nothing is asked. */
        val None: DialCheck = NoCheck

        /**
         * Only addresses meant to be reached across the internet: those whose [kind] is [IpKind.Public], which follows the IANA
         * IPv4 and IPv6 special-purpose address registries as of 2026-12-22. This host, private networks, link-local addresses with
         * the cloud metadata services on them, carrier NAT, multicast and reserved space are refused as [DialRefusal.NotPublic].
         *
         * Public-looking addresses that a cloud answers inside its own network are refused as [DialRefusal.CloudInternal] where they
         * are known. That list is never complete, and neither is an address check: an address of your own that is public by
         * number and trusted by position needs a check of its own.
         */
        val PublicAddressesOnly: DialCheck =
            object : DialCheck {
                override fun check(dial: DialCandidate): DialAnswer {
                    val ip = dial.address.ip
                    val kind = ip.kind
                    return when {
                        kind != IpKind.Public -> DialAnswer.Refuse(DialRefusal.NotPublic(kind))
                        ip.untranslated() in cloudInternal -> DialAnswer.Refuse(DialRefusal.CloudInternal)
                        else -> DialAnswer.Allow
                    }
                }

                override fun toString(): String = "DialCheck.PublicAddressesOnly"
            }
    }
}

private object NoCheck : DialCheck {
    override fun check(dial: DialCandidate): DialAnswer = DialAnswer.Allow

    override fun toString(): String = "DialCheck.None"
}

/** One address a connect is about to dial, as a [DialCheck] is asked about it. */
@Value
class DialCandidate(
    /**
     * The address and port that are dialled. Compare its IP address by [IpAddress.untranslated]: an IPv6 address may stand for an IPv4
     * one, and may carry an interface zone.
     */
    val address: SocketAddress,
    /** What the connect was asked for: the host it named ([Dial.identity]) and the port, whichever address that came to. */
    val target: Dial,
    /** What dials it. */
    val transport: DialTransport,
)

/** What dials a [DialCandidate]. */
enum class DialTransport {
    /** A TCP connection, with TLS or without. */
    Stream,

    /** A QUIC connection. */
    Quic,

    /** A connected UDP socket. */
    Datagram,
}

/** How a config's connects dial: whatever the target comes to, or only what a check allows. */
@InternalSocketApi
sealed interface Dialing {
    /** No check was set. A platform may resolve a name and pick its address itself. */
    data object Unchecked : Dialing

    /** Each address is resolved here and dialled only once [check] allows it. */
    @Value
    class Checked(
        val check: DialCheck,
    ) : Dialing
}

/** What setting [check] means: [DialCheck.None] is none. */
internal fun dialingBy(check: DialCheck): Dialing = if (check is NoCheck) Dialing.Unchecked else Dialing.Checked(check)

/**
 * Addresses that are public by number and answer inside a cloud's network. The other metadata addresses need no entry, because their
 * kind is not public: 169.254.169.254 (AWS, Azure, Google and most others), fd00:ec2::254 (AWS), fd20:ce::254 (Google),
 * 100.100.100.200 (Alibaba), 192.0.0.192 (Oracle).
 */
private val cloudInternal: Set<IpAddress> =
    setOf(
        // Azure's platform address (DHCP, DNS, the VM agent's wire server):
        // https://learn.microsoft.com/en-us/azure/virtual-network/what-is-ip-address-168-63-129-16
        IpAddress("168.63.129.16"),
    )

/** What a [DialCheck] answers. */
sealed interface DialAnswer {
    /** The address may be dialled. */
    data object Allow : DialAnswer

    /** The address must not be dialled, for [why]. */
    @Value
    class Refuse(
        val why: DialRefusal,
    ) : DialAnswer
}

/** Why an address was not dialled. A check's own reason is [Stated]; [CheckThrew] and [TranslationUnknown] only the library gives. */
sealed interface DialRefusal {
    /** The address is not one of the public internet: it is [kind]. */
    @Value
    class NotPublic(
        val kind: IpKind,
    ) : DialRefusal

    /** The address is public by number, and a cloud answers it inside its own network. */
    data object CloudInternal : DialRefusal

    /** The check's own reason, in [text]: for a log, not for the one who named the address. */
    @Value
    class Stated(
        val text: String,
    ) : DialRefusal

    /** The check threw [thrown] instead of answering. */
    @Value
    class CheckThrew internal constructor(
        val thrown: Throwable,
    ) : DialRefusal

    /** Whether the network translates the address to an IPv4 one (NAT64) could not be found out, for [why], so what it reaches is not known. */
    @Value
    class TranslationUnknown internal constructor(
        val why: ResolveFailure,
    ) : DialRefusal
}

/**
 * Asks this config's check about [address], an endpoint of [to] that [transport] is about to dial: returns when it may be dialled, and
 * throws a [TransportException] of [TransportFailure.Connect.NotAllowed] when not. Every dial of the library calls it, or [admitWithin],
 * right before it opens the socket. With no check it is one comparison.
 */
@InternalSocketApi
suspend fun TransportConfig.admit(
    address: SocketAddress,
    to: Dial,
    transport: DialTransport,
) = when (val how = dialing) {
    Dialing.Unchecked -> Unit
    is Dialing.Checked -> asked(how.check, DialCandidate(address, to, transport), Translations.ofThisPlatform)
}

/**
 * [admit], for a dial whose own [TransportConfig.connectTimeout] starts after it: a check that takes longer than one such timeout is
 * [TransportFailure.Timeout.CheckingAddress].
 */
@InternalSocketApi
suspend fun TransportConfig.admitWithin(
    address: SocketAddress,
    to: Dial,
    transport: DialTransport,
) = when (val how = dialing) {
    Dialing.Unchecked -> Unit
    is Dialing.Checked -> askedWithin(connectTimeout, how.check, DialCandidate(address, to, transport))
}

private suspend fun TransportConfig.askedWithin(
    limit: Duration,
    check: DialCheck,
    dial: DialCandidate,
) {
    clocks.monotonic.within(limit, {
        throw TransportException(
            TransportFailure.Timeout.CheckingAddress(limit, Dialed.Endpoint(dial.address, dial.target), LocalStall.Unsupported),
        )
    }) { asked(check, dial, Translations.ofThisPlatform) }
}

internal suspend fun TransportConfig.asked(
    check: DialCheck,
    dial: DialCandidate,
    translations: Translations,
) {
    when (val answer = answerTo(check, dial, translations)) {
        DialAnswer.Allow -> Unit
        is DialAnswer.Refuse ->
            throw TransportException(TransportFailure.Connect.NotAllowed(Dialed.Endpoint(dial.address, dial.target), answer.why))
    }
}

private suspend fun TransportConfig.answerTo(
    check: DialCheck,
    dial: DialCandidate,
    translations: Translations,
): DialAnswer =
    when (val asIs = answerOnAWorker(check, dial)) {
        is DialAnswer.Refuse -> asIs
        DialAnswer.Allow ->
            when (val translated = translations.of(dial.address.ip)) {
                Translated.Not -> asIs
                is Translated.To -> {
                    val reached = SocketAddress(translated.address, dial.address.port)
                    answerOnAWorker(check, DialCandidate(reached, dial.target, dial.transport))
                }
                is Translated.Unknown -> DialAnswer.Refuse(DialRefusal.TranslationUnknown(translated.why))
            }
    }

/**
 * The check's answer, given on [TransportConfig.endWork]: a worker, or the dispatcher a simulation steps. It runs in a scope of its own
 * and the caller only awaits it, as a blocking resolver does ([BlockingHostResolver]): a cancel or a timeout does not wait for a check
 * that blocks, and what it answers later is dropped.
 */
private suspend fun TransportConfig.answerOnAWorker(
    check: DialCheck,
    dial: DialCandidate,
): DialAnswer {
    val running =
        CoroutineScope(endWork).async {
            try {
                // Exhaustive, so an answer that is none (null from Java) throws here and is a refusal.
                val answer = check.check(dial)
                when (answer) {
                    DialAnswer.Allow -> DialAnswer.Allow
                    is DialAnswer.Refuse -> answer
                }
            } catch (thrown: Throwable) {
                DialAnswer.Refuse(DialRefusal.CheckThrew(thrown))
            }
        }
    try {
        return running.await()
    } catch (e: CancellationException) {
        running.cancel()
        throw e
    }
}
