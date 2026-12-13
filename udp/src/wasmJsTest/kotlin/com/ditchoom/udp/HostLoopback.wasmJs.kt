package com.ditchoom.udp

/**
 * wasmJs has no raw UDP (`UdpSocket` throws, as in a JS browser), so no test that opens a socket runs here: the build
 * excludes them by name, and this actual exists only so that the common suites that ask the host compile. Reaching it
 * means a socket suite escaped that exclusion, which must be loud.
 */
internal actual val hostLoopback =
    HostLoopback { error("wasmJs has no raw UDP: a socket suite escaped the wasmJs test filter in udp/build.gradle.kts") }
