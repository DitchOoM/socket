package com.ditchoom.tcp

/**
 * Whether this host lets a program without privilege listen on every address at a port below 1024 (macOS and Windows do; Linux asks
 * root or `net.ipv4.ip_unprivileged_port_start`, and the browser has no listeners). A fact about the operating system, read from its
 * name: a probe by a bind would be the code under test.
 */
internal expect val hostLetsAnyoneListenBelow1024OnEveryAddress: Boolean
