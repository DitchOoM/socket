package com.ditchoom.transport.network

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.flow.Flow

/** Where the network of a device's other radio comes from. [StandbyClaims] decides when one is asked for. */
@EngineApi
sealed interface StandbySource {
    /** This device gives no network beside its default one: [StandbyLink.KeepReady] is not held, and nothing is asked for. */
    data object None : StandbySource

    /** Another radio's network can be claimed for a late answer or a silence, and given back; it cannot be kept ready. */
    interface Claimable : StandbySource {
        /** How often this process claims a radio for an answer that is only late: one pace for every protocol and connection. */
        val pace: StandbyPace

        /** What the user leaves of [radio]'s network, as far as it is known before one is claimed: Data Saver forbids cellular. */
        fun useAhead(radio: NetworkKind.Radio): RadioTerms

        /**
         * Claims the network of [radio] [beside] the default one, where a connection may go, until the claim is released, or
         * [CLAIM_LIMIT] passed without a network: a request of the platform's then ends by itself.
         */
        fun <R : NetworkKind.Radio> claim(
            beside: BesideDefault.May,
            radio: R,
        ): StandbyHold<R>
    }

    /** Cellular can be kept ready too, for as long as the application asks ([StandbyLink.KeepReady]). */
    interface Holdable : Claimable {
        /** Whether the platform refused it (a missing permission). */
        fun standing(): StandbyGrant

        /** Keeps cellular ready [beside] the default network, where a connection may go, until the hold is released. */
        fun keep(beside: BesideDefault.May): StandbyHold<NetworkKind.Cellular>
    }
}

/**
 * The radios of this device, one source for the whole process: Android's, claimed or kept; an iPhone's or iPad's, claimed; none elsewhere.
 * Everybody who claims through it shares its [StandbySource.Claimable.pace].
 */
@EngineApi
expect val standbySourceOfThisDevice: StandbySource

/** Whether a standby link can be held as asked. */
@EngineApi
enum class StandbyGrant { Granted, NotHeld }

/** Whether this device can do what [link] asks: a protocol refuses [StandbyLink.KeepReady] in its own words where it is not held. */
@EngineApi
fun StandbySource.grants(link: StandbyLink): StandbyGrant =
    when (link) {
        is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> StandbyGrant.Granted
        is StandbyLink.KeepReady ->
            when (this) {
                is StandbySource.None -> StandbyGrant.NotHeld
                is StandbySource.Holdable -> standing()
                is StandbySource.Claimable -> StandbyGrant.NotHeld
            }
    }

/** What is known of an app's use of a radio's network. */
@EngineApi
sealed interface RadioTerms {
    /** The platform says: [use]. */
    @Value
    class Said(
        val use: NetworkUse,
    ) : RadioTerms

    /** Nothing speaks against it, and whether it is roaming the platform does not say. */
    data object RoamingUnsaid : RadioTerms
}

/** One claim on the network of radio [R]: what it attaches now, each change on [changes], until [release]. */
@EngineApi
interface StandbyHold<out R : NetworkKind.Radio> {
    /** What the radio attaches now. */
    fun now(): StandbyNow

    /** Emits at each change of [now]. */
    val changes: Flow<StandbyNow>

    /** Releases the claim; the platform's request ends with the last claim. Called once. */
    fun release()
}

/** What a radio attaches. */
@EngineApi
sealed interface StandbyNow {
    data object Unattached : StandbyNow

    /** [network], which [pin] names to a socket ([AllowedRoutes.on] puts one on it), on what [terms] the app may use it. */
    @Value
    class Attached(
        val network: NetworkId,
        val pin: NetworkPin,
        val terms: RadioTerms,
    ) : StandbyNow
}

/** Whether a connection may move onto a network. */
internal enum class MayMove { Yes, No }

/**
 * Whether a connection asked to keep this link moves onto a network of [terms]: roaming too, unless the app says at home. A
 * network that may be roaming, for all the platform says, is not one at home.
 */
internal fun StandbyLink.takes(terms: RadioTerms): MayMove =
    when (terms) {
        is RadioTerms.Said -> takes(terms.use)
        is RadioTerms.RoamingUnsaid -> takes(NetworkUse.Roaming)
    }

private fun StandbyLink.takes(use: NetworkUse): MayMove =
    when (this) {
        is StandbyLink.DefaultLinkOnly -> MayMove.No
        is StandbyLink.KeepReady, is StandbyLink.OnDemand ->
            when (use) {
                is NetworkUse.Home, is NetworkUse.Roaming -> MayMove.Yes
                is NetworkUse.Forbidden -> MayMove.No
            }
        is StandbyLink.OnDemandNotRoaming ->
            when (use) {
                is NetworkUse.Home -> MayMove.Yes
                is NetworkUse.Roaming, is NetworkUse.Forbidden -> MayMove.No
            }
    }
