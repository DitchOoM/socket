@file:OptIn(InternalStandbyApi::class)

package com.ditchoom.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import com.ditchoom.outcome.Value
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import android.net.NetworkCapabilities as AndroidNetworkCapabilities

/**
 * Keeps cellular data attached while another network is the default, for as long as anything
 * [holds][hold] it.
 *
 * Android brings cellular data down while Wi-Fi is the default network and brings it back only after
 * it has declared Wi-Fi lost. One `ConnectivityManager.requestNetwork` for `TRANSPORT_CELLULAR` +
 * `NET_CAPABILITY_INTERNET` keeps it up; that request is registered when the first hold is taken and
 * unregistered when the last is closed, however many holders share it. [state] names the network the
 * platform produced, which a socket can be pinned to with `Network.bindSocket` while the default route
 * still points elsewhere.
 *
 * Holding costs standby battery: the modem keeps a data bearer instead of detaching. It costs no data
 * until something sends over it.
 *
 * Requires `android.permission.CHANGE_NETWORK_STATE` (declared by this module's manifest). Without it,
 * or without an application `Context`, the hold is still counted and [state] reports
 * [CellularStandbyState.Refused].
 */
class CellularStandby internal constructor(
    private val registrar: StandbyRegistrar,
) {
    private val _state = MutableStateFlow<CellularStandbyState>(CellularStandbyState.Released)

    /** What the shared request is doing now. Every transition is one compare-and-set on this value. */
    val state: StateFlow<CellularStandbyState> = _state.asStateFlow()

    /** Take a hold. The request is registered on the first one; close the returned hold to release it. */
    fun hold(): CellularStandbyHold = hold(StandbyWait.Unbounded)

    /**
     * Take a hold that waits for a network no longer than [wait]: the platform ends a request nobody else keeps by itself
     * once that has passed with none, also while this process is frozen and could not close it. A hold that joins a request
     * already made waits for what is left of it.
     */
    @InternalStandbyApi
    fun hold(wait: StandbyWait): CellularStandbyHold {
        try {
            acquire(wait)
        } catch (e: RuntimeException) {
            // The platform failed in a way nobody knows, which the caller is told: it holds nothing, so nothing stays counted.
            release(wait)
            throw e
        }
        return CellularStandbyHold(this, wait)
    }

    private fun acquire(wait: StandbyWait) {
        while (true) {
            val current = _state.value
            val next =
                when (current) {
                    CellularStandbyState.Released -> CellularStandbyState.Requesting(StandbyHolds.NONE + wait, StandbyRegistration(this))
                    is CellularStandbyState.Requesting -> CellularStandbyState.Requesting(current.holds + wait, current.registration)
                    is CellularStandbyState.Attached ->
                        CellularStandbyState.Attached(
                            current.holds + wait,
                            current.network,
                            current.link,
                            current.use,
                            current.registration,
                        )
                    is CellularStandbyState.Refused -> CellularStandbyState.Refused(current.holds + wait, current.reason)
                }
            if (!_state.compareAndSet(current, next)) continue
            if (next is CellularStandbyState.Requesting && current == CellularStandbyState.Released) {
                register(next.registration, wait)
            } else {
                renew(wait)
            }
            return
        }
    }

    internal fun release(wait: StandbyWait) {
        while (true) {
            val current = _state.value
            val held =
                when (current) {
                    CellularStandbyState.Released -> error("a standby hold was released more times than it was taken")
                    is CellularStandbyState.Held -> current
                }
            val left = held.holds - wait
            val next =
                when {
                    left == StandbyHolds.NONE -> CellularStandbyState.Released
                    else -> held.heldBy(left)
                }
            if (!_state.compareAndSet(current, next)) continue
            if (next != CellularStandbyState.Released) return
            when (held) {
                is CellularStandbyState.Requesting -> retire(held.registration)
                is CellularStandbyState.Attached -> retire(held.registration)
                is CellularStandbyState.Refused -> Unit
            }
            return
        }
    }

    private fun retire(registration: StandbyRegistration) {
        if (registration.retire()) registrar.unregister(registration.callback)
    }

    /**
     * Register [registration] with the platform, to end by itself after [wait]. A release can race this: it may retire the
     * registration before the platform call returns, in which case the registration unregisters itself
     * here, so the request is never left behind with no holder.
     */
    private fun register(
        registration: StandbyRegistration,
        wait: StandbyWait,
    ) {
        val answer =
            try {
                registrar.register(registration.callback, wait)
            } catch (e: RuntimeException) {
                // Never registered: the next hold asks afresh, whoever still holds this one.
                registration.retire()
                throw e
            }
        when (answer) {
            StandbyRegistrar.Outcome.Registered -> if (!registration.markRegistered()) registrar.unregister(registration.callback)
            is StandbyRegistrar.Outcome.Refused ->
                _state.update { current ->
                    if (current is CellularStandbyState.Requesting && current.registration === registration) {
                        CellularStandbyState.Refused(current.holds, answer.reason)
                    } else {
                        current
                    }
                }
        }
    }

    /**
     * Registers afresh, to end after [wait], or never if a hold standing now is unbounded, when the request the holders
     * share has ended by itself. Does nothing while it stands.
     */
    private fun renew(wait: StandbyWait) {
        while (true) {
            val current = _state.value
            if (current !is CellularStandbyState.Requesting || current.registration.standing() == Standing.Registered) return
            val next = CellularStandbyState.Requesting(current.holds, StandbyRegistration(this))
            if (!_state.compareAndSet(current, next)) continue
            return register(next.registration, if (next.holds.unbounded > 0) StandbyWait.Unbounded else wait)
        }
    }

    /** The platform ended [registration]'s request, no network having come in time: it stands on for a hold that waits without a bound. */
    internal fun onUnavailable(registration: StandbyRegistration) {
        registration.retire()
        val current = _state.value
        if (current !is CellularStandbyState.Held || current.holds.unbounded == 0) return
        try {
            renew(StandbyWait.Unbounded)
        } catch (_: RuntimeException) {
            // On the platform's thread nobody could take it, and it would end the app: the next hold asks again.
        }
    }

    /** What the user leaves of this radio's network, as far as it is known before one is there: Data Saver forbids cellular. */
    @InternalStandbyApi
    fun useAhead(): NetworkUse =
        when (registrar.radio) {
            is NetworkKind.Cellular ->
                when (registrar.dataSaver()) {
                    DataSaver.On -> NetworkUse.Forbidden
                    DataSaver.Off -> NetworkUse.Home
                }
            // Most Wi-Fi is not metered, which Data Saver leaves alone: known once it is there.
            is NetworkKind.Wifi -> NetworkUse.Home
        }

    /** Read with each report of the platform's: a hold taken for one silence reads it afresh. */
    internal fun dataSaver(): DataSaver = registrar.dataSaver()

    internal fun onCapabilities(
        registration: StandbyRegistration,
        network: Network,
        link: NetworkState,
        use: NetworkUse,
    ) {
        _state.update { current ->
            when {
                current is CellularStandbyState.Requesting && current.registration === registration ->
                    CellularStandbyState.Attached(current.holds, network, link, use, registration)
                current is CellularStandbyState.Attached && current.registration === registration ->
                    CellularStandbyState.Attached(current.holds, network, link, use, registration)
                else -> current
            }
        }
    }

    internal fun onLost(
        registration: StandbyRegistration,
        network: Network,
    ) {
        _state.update { current ->
            if (current is CellularStandbyState.Attached && current.registration === registration && current.network == network) {
                CellularStandbyState.Requesting(current.holds, registration)
            } else {
                current
            }
        }
    }

    companion object {
        private val processWide: CellularStandby by lazy { CellularStandby(ApplicationContextRegistrar(NetworkKind.Cellular)) }
        private val processWideWifi: CellularStandby by lazy { CellularStandby(ApplicationContextRegistrar(NetworkKind.Wifi)) }

        /**
         * The one [CellularStandby] for the process, using the application `Context` this module
         * captured at startup (see [NetworkMonitor.Companion.installAndroidApplicationContext]). The
         * `Context` is read when a request is registered, not when this is first called.
         */
        fun processDefault(): CellularStandby = processWide

        /**
         * The process's one shared request for the network of [radio]: [processDefault], or the same for Wi-Fi beside a
         * cellular default, which turns no radio on and names a network the phone has joined but does not route over. One
         * request however many connections hold it, as Android allows an app a hundred.
         */
        @InternalStandbyApi
        fun processDefault(radio: NetworkKind.Radio): CellularStandby =
            when (radio) {
                is NetworkKind.Cellular -> processWide
                is NetworkKind.Wifi -> processWideWifi
            }
    }
}

/** One holder's claim on a [CellularStandby]. [close] releases it; closing twice releases once. */
class CellularStandbyHold internal constructor(
    private val standby: CellularStandby,
    private val wait: StandbyWait,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    /** The shared request's state; the same value for every holder. */
    val state: StateFlow<CellularStandbyState> get() = standby.state

    override fun close() {
        if (closed.compareAndSet(false, true)) standby.release(wait)
    }
}

/**
 * What a [CellularStandby]'s shared request is doing. Every state but [Released] counts its
 * [holders][Held.holders].
 */
sealed interface CellularStandbyState {
    /** Nothing holds the standby link, so no request is registered. */
    data object Released : CellularStandbyState

    /** A state in which at least one hold is open. */
    sealed interface Held : CellularStandbyState {
        val holders: Int
    }

    /** The request is registered and the platform has not produced a cellular network for it yet. */
    @Value
    class Requesting internal constructor(
        internal val holds: StandbyHolds,
        internal val registration: StandbyRegistration,
    ) : Held {
        override val holders: Int get() = holds.count

        override fun toString(): String = "Requesting(holders=$holders)"
    }

    /**
     * The platform produced [network] for the request, and [link] is its latest capabilities as the
     * same ladder [AndroidNetworkMonitor] publishes. A socket pinned to [network] with
     * `Network.bindSocket` routes over it whatever the default network is.
     */
    @Value
    class Attached internal constructor(
        internal val holds: StandbyHolds,
        val network: Network,
        val link: NetworkState,
        /** Whether this app may send over [network] now. */
        val use: NetworkUse,
        internal val registration: StandbyRegistration,
    ) : Held {
        override val holders: Int get() = holds.count

        override fun toString(): String = "Attached(holders=$holders, link=$link, use=$use)"
    }

    /** The platform refused the request, for [reason]. Held until the last holder closes; the next hold asks again. */
    @Value
    class Refused internal constructor(
        internal val holds: StandbyHolds,
        val reason: CellularStandbyRefusal,
    ) : Held {
        override val holders: Int get() = holds.count

        override fun toString(): String = "Refused(holders=$holders, reason=$reason)"
    }
}

/** The holds that share a request, by how long they wait for a network. */
@Value
internal class StandbyHolds(
    val unbounded: Int,
    val bounded: Int,
) {
    val count: Int get() = unbounded + bounded

    operator fun plus(wait: StandbyWait): StandbyHolds = moved(wait, 1)

    operator fun minus(wait: StandbyWait): StandbyHolds = moved(wait, -1)

    private fun moved(
        wait: StandbyWait,
        by: Int,
    ): StandbyHolds =
        when (wait) {
            is StandbyWait.Unbounded -> StandbyHolds(unbounded + by, bounded)
            is StandbyWait.AtMost -> StandbyHolds(unbounded, bounded + by)
        }

    companion object {
        val NONE = StandbyHolds(0, 0)
    }
}

internal val CellularStandbyState.Held.holds: StandbyHolds
    get() =
        when (this) {
            is CellularStandbyState.Requesting -> holds
            is CellularStandbyState.Attached -> holds
            is CellularStandbyState.Refused -> holds
        }

/** This state with [left] holding it. */
private fun CellularStandbyState.Held.heldBy(left: StandbyHolds): CellularStandbyState.Held =
    when (this) {
        is CellularStandbyState.Requesting -> CellularStandbyState.Requesting(left, registration)
        is CellularStandbyState.Attached -> CellularStandbyState.Attached(left, network, link, use, registration)
        is CellularStandbyState.Refused -> CellularStandbyState.Refused(left, reason)
    }

/** How long a hold waits for the platform to bring a network; one that came is held until the hold is closed. */
@InternalStandbyApi
sealed interface StandbyWait {
    data object Unbounded : StandbyWait

    @Value
    class AtMost(
        val limit: Duration,
    ) : StandbyWait
}

/** A seam between this library's own modules, not a supported API: it changes without deprecation. */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This is a seam between socket's own modules, not a supported API: it changes without deprecation.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class InternalStandbyApi

/** Why a [CellularStandby] request could not be registered. */
sealed interface CellularStandbyRefusal {
    /**
     * `ConnectivityManager.requestNetwork` threw: the merged manifest lacks
     * `android.permission.CHANGE_NETWORK_STATE`. [cause] is the platform's exception.
     */
    @Value
    class MissingPermission(
        val cause: SecurityException,
    ) : CellularStandbyRefusal

    /** No application `Context` was captured, so there is no `ConnectivityManager` to ask. */
    data object NoApplicationContext : CellularStandbyRefusal

    /** `requestNetwork` threw [cause]: the app already holds as many network requests as Android allows (100). */
    @Value
    class TooManyRequests(
        val cause: RuntimeException,
    ) : CellularStandbyRefusal
}

/** Whether a [StandbyRegistration] still asks the platform for a network. */
internal enum class Standing { Registered, Over }

/**
 * One registration of the shared request, and the callback the platform reports on. Its [phase] makes
 * register and unregister happen once each, in that order, whichever of an acquire and a release
 * reaches the platform first.
 */
internal class StandbyRegistration(
    private val owner: CellularStandby,
) {
    private sealed interface Phase {
        data object Pending : Phase

        data object Registered : Phase

        data object Retired : Phase
    }

    private val phase = AtomicReference<Phase>(Phase.Pending)

    /** Whether the request stands, or is being made; retired, by a release or by its own end, it never stands again. */
    fun standing(): Standing =
        when (phase.get()) {
            Phase.Pending, Phase.Registered -> Standing.Registered
            Phase.Retired -> Standing.Over
        }

    /** Whether the platform call completed before a release retired this registration. */
    fun markRegistered(): Boolean = phase.compareAndSet(Phase.Pending, Phase.Registered)

    /** Retire this registration. Returns whether it was registered, and so is the caller's to unregister. */
    fun retire(): Boolean = phase.getAndSet(Phase.Retired) == Phase.Registered

    val callback: ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            /** The last capabilities of each network, and the networks blocked for this app: the platform's callback thread only. */
            private val known = HashMap<Network, AndroidNetworkCapabilities>()
            private val blocked = HashSet<Network>()

            override fun onCapabilitiesChanged(
                network: Network,
                caps: AndroidNetworkCapabilities,
            ) {
                known[network] = caps
                publish(network, caps)
            }

            /** Data Saver or a background restriction: the capabilities keep reading usable meanwhile. API 29+. */
            override fun onBlockedStatusChanged(
                network: Network,
                blocked: Boolean,
            ) {
                if (blocked) this.blocked += network else this.blocked -= network
                known[network]?.let { publish(network, it) }
            }

            override fun onLost(network: Network) {
                known -= network
                blocked -= network
                owner.onLost(this@StandbyRegistration, network)
            }

            override fun onUnavailable() = owner.onUnavailable(this@StandbyRegistration)

            private fun publish(
                network: Network,
                caps: AndroidNetworkCapabilities,
            ) = owner.onCapabilities(
                this@StandbyRegistration,
                network,
                standbyLinkState(network, caps),
                if (network in blocked) NetworkUse.Forbidden else useOf(caps, owner.dataSaver()),
            )
        }
}

/** Whether the user has Data Saver on for this app. */
internal enum class DataSaver { Off, On }

/** Data Saver forbids a metered network; short of that a roaming network is told apart from one at home. */
private fun useOf(
    caps: AndroidNetworkCapabilities,
    dataSaver: DataSaver,
): NetworkUse =
    when {
        dataSaver == DataSaver.On && !caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkUse.Forbidden
        caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) -> NetworkUse.Home
        else -> NetworkUse.Roaming
    }

/** The request's capabilities on the same ladder [AndroidNetworkMonitor] publishes the default network on. */
private fun standbyLinkState(
    network: Network,
    caps: AndroidNetworkCapabilities,
): NetworkState =
    androidNetworkState(
        id =
            androidNetworkId(
                hasWifi = caps.hasTransport(AndroidNetworkCapabilities.TRANSPORT_WIFI),
                hasCellular = caps.hasTransport(AndroidNetworkCapabilities.TRANSPORT_CELLULAR),
                hasEthernet = caps.hasTransport(AndroidNetworkCapabilities.TRANSPORT_ETHERNET),
                hasVpn = caps.hasTransport(AndroidNetworkCapabilities.TRANSPORT_VPN),
                handle = network.networkHandle,
            ),
        hasInternet = caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_INTERNET),
        hasValidated = caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_VALIDATED),
        hasCaptivePortal = caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        notSuspended = caps.hasCapability(AndroidNetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
        blockedForApp = false,
    )

/** The platform half of a [CellularStandby]: registers and unregisters one callback. A seam for tests. */
internal interface StandbyRegistrar {
    /** The radio whose network is asked for. */
    val radio: NetworkKind.Radio

    sealed interface Outcome {
        data object Registered : Outcome

        data class Refused(
            val reason: CellularStandbyRefusal,
        ) : Outcome
    }

    /** Registers the request, which ends by itself with `onUnavailable` once [wait] passed with no network. */
    fun register(
        callback: ConnectivityManager.NetworkCallback,
        wait: StandbyWait,
    ): Outcome

    fun unregister(callback: ConnectivityManager.NetworkCallback)

    fun dataSaver(): DataSaver
}

/** [StandbyRegistrar] over one [ConnectivityManager], for the network of [radio] that reaches the internet. */
internal class ConnectivityManagerRegistrar(
    private val connectivityManager: ConnectivityManager,
    override val radio: NetworkKind.Radio,
) : StandbyRegistrar {
    internal val request: NetworkRequest = internetRequestOn(radio.androidTransport)

    override fun register(
        callback: ConnectivityManager.NetworkCallback,
        wait: StandbyWait,
    ): StandbyRegistrar.Outcome =
        try {
            when (wait) {
                is StandbyWait.Unbounded -> connectivityManager.requestNetwork(request, callback)
                is StandbyWait.AtMost ->
                    connectivityManager.requestNetwork(request, callback, wait.limit.inWholeMilliseconds.toInt())
            }
            StandbyRegistrar.Outcome.Registered
        } catch (e: SecurityException) {
            StandbyRegistrar.Outcome.Refused(CellularStandbyRefusal.MissingPermission(e))
        } catch (e: RuntimeException) {
            when (val failure = registerFailureOf(e)) {
                is RegisterFailure.TooManyRequests -> StandbyRegistrar.Outcome.Refused(CellularStandbyRefusal.TooManyRequests(e))
                is RegisterFailure.Other -> throw failure.thrown
            }
        }

    override fun unregister(callback: ConnectivityManager.NetworkCallback) {
        connectivityManager.unregisterNetworkCallback(callback)
    }

    override fun dataSaver(): DataSaver =
        when (connectivityManager.restrictBackgroundStatus) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> DataSaver.On
            else -> DataSaver.Off
        }
}

/**
 * [StandbyRegistrar] over the captured application `Context`, read at registration so a `Context`
 * installed after [CellularStandby.processDefault] was first called is still used.
 */
private class ApplicationContextRegistrar(
    override val radio: NetworkKind.Radio,
) : StandbyRegistrar {
    override fun register(
        callback: ConnectivityManager.NetworkCallback,
        wait: StandbyWait,
    ): StandbyRegistrar.Outcome {
        val context =
            androidApplicationContext()
                ?: return StandbyRegistrar.Outcome.Refused(CellularStandbyRefusal.NoApplicationContext)
        return ConnectivityManagerRegistrar(context.connectivityManager(), radio).register(callback, wait)
    }

    override fun unregister(callback: ConnectivityManager.NetworkCallback) {
        // Only a registered callback is ever unregistered, and registering needed a Context.
        val context = checkNotNull(androidApplicationContext()) { "a standby request was registered without a Context" }
        ConnectivityManagerRegistrar(context.connectivityManager(), radio).unregister(callback)
    }

    override fun dataSaver(): DataSaver {
        val context = androidApplicationContext() ?: return DataSaver.Off
        return ConnectivityManagerRegistrar(context.connectivityManager(), radio).dataSaver()
    }

    private fun Context.connectivityManager(): ConnectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
}
