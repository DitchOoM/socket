package com.ditchoom.transport

/** The network this device has now. Never waits for the network: the system is asked for a route, and nothing is sent. */
internal expect suspend fun networkNow(): AskedOn

/**
 * Runs [dial] over the sockets of this system, and lets its failure say that there is no network exactly where this device says so.
 *
 * A system says "network unreachable" both when it has no network and when only this one address has no way, as an IPv6 address on an IPv4
 * network. So the device is asked, and only after that failure.
 */
@InternalSocketApi
suspend fun <T> asThisDeviceSays(dial: suspend () -> T): T = asThisDeviceSays(::networkNow, dial)

internal suspend fun <T> asThisDeviceSays(
    network: suspend () -> AskedOn,
    dial: suspend () -> T,
): T =
    try {
        dial()
    } catch (e: TransportException) {
        val failure = e.failure
        throw if (failure is TransportFailure.Connect.NetworkUnreachable && network().device == DeviceNetwork.Some) {
            TransportException(TransportFailure.Connect.HostUnreachable(failure.dialed, failure.platform), e)
        } else {
            e
        }
    }

/**
 * Runs [lookup] through the resolver of this system, and lets its failure say that there is no network where this device says so: a lookup
 * fails with the same words offline and for a name that does not exist. Not for a resolver of the app's own, whose network may be another.
 */
@InternalSocketApi
suspend fun <T> lookedUpAsThisDeviceSays(lookup: suspend () -> T): T = lookedUpAsThisDeviceSays(::networkNow, lookup)

internal suspend fun <T> lookedUpAsThisDeviceSays(
    network: suspend () -> AskedOn,
    lookup: suspend () -> T,
): T =
    try {
        lookup()
    } catch (e: TransportException) {
        val failure = e.failure
        val asked = failure is TransportFailure.UnknownHost.ResolveFailed && failure.why.mayBeOffline
        throw if (asked && network().device == DeviceNetwork.None) {
            TransportException(TransportFailure.UnknownHost.ResolveFailed(failure.name, ResolveFailure.NoNetwork), e)
        } else {
            e
        }
    }

/** What this device says of its network. */
@InternalSocketApi
enum class DeviceNetwork {
    /** It has one, so what has no way is that one address. */
    Some,

    /** It has none. */
    None,

    /** It does not say, or was not asked: the failure stays as it is. */
    Unsaid,
}

/** What this device says of its network now, for a dial of datagrams that had no way. Asked only after such a failure, never of a fake network. */
@InternalSocketApi
suspend fun deviceNetwork(): DeviceNetwork = networkNow().device

private val AskedOn.device: DeviceNetwork
    get() =
        when (this) {
            is AskedOn.DefaultNetwork -> if (sources.isEmpty()) DeviceNetwork.None else DeviceNetwork.Some
            AskedOn.Unseen -> DeviceNetwork.Unsaid
        }

/** Whether a lookup without a network fails so. One whose name does not exist, or that was never made, does not. */
private val ResolveFailure.mayBeOffline: Boolean
    get() =
        when (this) {
            ResolveFailure.Unexplained, ResolveFailure.TimedOut, is ResolveFailure.Os -> true
            ResolveFailure.NotFound, ResolveFailure.NoNetwork, ResolveFailure.NotAsked, ResolveFailure.Unsupported -> false
        }
