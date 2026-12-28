package com.ditchoom.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference

/**
 * The networks the Android monitor knows, each by the platform's own handle of it ([N], `android.net.Network`), and the addresses each has
 * ([addresses]), by who will say when one ends. Written by the monitor's start and by the platform's callback thread, each write one
 * compare-and-set.
 */
internal class KnownLinks<N : Any> {
    /** Who told of a network, and so who tells of its end. */
    private enum class ToldBy {
        /** Read as the monitor started. The callback for every network tells of it in its first words, unless it ended before that callback stood. */
        Start,

        /** The default network's callback: it says no more of a network that is the default no longer. */
        Default,

        EveryNetwork,
    }

    private class Link(
        val id: NetworkId,
        val addresses: List<String>,
        val by: ToldBy,
    )

    private val links = AtomicReference<Map<N, Link>>(emptyMap())
    private val _addresses = MutableStateFlow<LinkAddresses>(LinkAddresses.Reported(emptyMap()))
    val addresses: StateFlow<LinkAddresses> = _addresses.asStateFlow()

    /** [network] was there as the monitor started. */
    fun atStart(
        network: N,
        id: NetworkId,
        addresses: List<String>,
    ) = write { if (network in it) it else it + (network to Link(id, addresses, ToldBy.Start)) }

    /** The default network is [network]. */
    fun asDefault(
        network: N,
        id: NetworkId,
        addresses: List<String>,
    ) = write {
        val by = if (it[network]?.by == ToldBy.EveryNetwork) ToldBy.EveryNetwork else ToldBy.Default
        it + (network to Link(id, addresses, by))
    }

    /** The default network is [network] no longer: forgotten, unless the callback for every network says when it ends. */
    fun noLongerDefault(network: N) = write { if (it[network]?.by == ToldBy.EveryNetwork) it else it - network }

    /**
     * The callback for every network says [network] is [id]; its addresses follow, and until then it keeps those it has. That callback's first words
     * are each network there is, once: a second word of one means they are over, and a network read at the start and not among them has ended.
     */
    fun heard(
        network: N,
        id: NetworkId,
    ) = write {
        val known = it[network]
        val heard = it + (network to Link(id, known?.addresses.orEmpty(), ToldBy.EveryNetwork))
        when (known?.by) {
            ToldBy.EveryNetwork -> heard.withoutThoseOfTheStart()
            ToldBy.Start, ToldBy.Default, null -> heard
        }
    }

    /** The callback for every network says [network] has [addresses]. */
    fun heard(
        network: N,
        addresses: List<String>,
    ) = write { it[network]?.let { known -> it + (network to Link(known.id, addresses, known.by)) } ?: it }

    /** [network] has ended. Said by the callback for every network its first words are over too. */
    fun ended(network: N) = write { it - network }

    /** What was read at the start and nobody has told of since is forgotten: it has ended, or nobody will say when it does. */
    fun startIsOver() = write { it.withoutThoseOfTheStart() }

    private fun Map<N, Link>.withoutThoseOfTheStart(): Map<N, Link> =
        if (values.any { it.by == ToldBy.Start }) filterValues { it.by != ToldBy.Start } else this

    private inline fun write(change: (Map<N, Link>) -> Map<N, Link>) {
        while (true) {
            val was = links.get()
            val now = change(was)
            if (now === was) return
            if (links.compareAndSet(was, now)) break
        }
        // Whoever wrote last also publishes last, or the other one's older view would stand.
        do {
            val shown = links.get()
            _addresses.value = androidLinkAddresses(shown.values.map { it.id to it.addresses })
        } while (links.get() !== shown)
    }
}

/** A view holding the networks the monitor knows, each with the addresses it carries. One without an identity is none it can name. */
internal fun androidLinkAddresses(links: List<Pair<NetworkId, List<String>>>): LinkAddresses =
    LinkAddresses.Reported(
        links
            .filter { (id, _) -> id != NetworkId.Unidentified }
            .associate { (id, addresses) -> id to linkAddressesOf(addresses) },
    )
