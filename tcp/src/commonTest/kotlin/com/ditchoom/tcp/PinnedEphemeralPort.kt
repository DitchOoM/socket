package com.ditchoom.tcp

/**
 * The one port this host hands out as a client's own port, when its ephemeral range holds exactly one (Linux
 * `net.ipv4.ip_local_port_range` set to `P P`, which a network namespace's owner may do without privilege), else null. A client that
 * dials this port on its own machine must be given that same port as its own, so it is connected to itself: the case a forced test needs,
 * which an unpinned host meets once in some hundreds of dials. Read from the host, so that a lane that pins the range runs the test
 * and no other lane needs a switch.
 */
internal expect fun pinnedEphemeralPort(): Int?
