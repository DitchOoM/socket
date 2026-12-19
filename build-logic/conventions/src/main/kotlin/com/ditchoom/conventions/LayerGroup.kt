package com.ditchoom.conventions

/**
 * The ordered layer groups, lowest first. A module may depend on any LOWER group; on a peer in its OWN group only when its
 * `layer { }` block names it with `mayUse`; never on a HIGHER group.
 */
enum class LayerGroup {
    /** Plain types every other layer names: addresses, outcomes, codes. */
    Vocabulary,

    /** The contracts a consumer programs against and may replace. */
    Contracts,

    /** The engines that implement the contracts: loops, transports' cores. */
    Engines,

    /** Optional additions to a transport: file, trace, network adapters. */
    TransportAddOns,

    /** Protocols built over the transports: HTTP, MQTT, WebTransport. */
    Protocols,

    /** Clients and adapters an application uses directly. */
    ClientsAndAdapters,
    ;

    /** The group name as written in messages. */
    val label: String get() = name
}
