package com.ditchoom.benchmark.native

internal val ALL: List<() -> Bench> =
    listOf(
        { QuicLongLived(64) },
        { QuicLongLived(1024) },
        { QuicDatagramGuarded(64) },
        { QuicDatagramRaw(64) },
        { QuicStreamPerRequest() },
        { QuicBulk() },
        { QuicBulk(1024) },
        { TcpRoundTrip(64) },
        { TcpGatheredRoundTrip(1024) },
        { TcpGatheredRoundTrip(65536) },
        { TcpBurst() },
        { TcpCodecEcho(56) },
        { TcpCodecEcho(65536) },
        { UdpEcho(64) },
        { TcpUdpMixed(64) },
        { UdpEcho(64, "::1") },
        { TcpUdpMixed(64, "::1") },
    )

internal fun names(): List<String> = ALL.map { it().name }

/** The wire benchmarks: one client process against a `--serve` process on another machine. Not part of `all`. */
internal val WIRE: List<() -> Bench> =
    listOf(
        { WireQuicBulk() },
        { WireQuicRtt(64) },
        { WireQuicHandshake(1) },
        { WireQuicHandshake(8) },
        { WireQuicPeers(256) },
        { WireTcpBulk() },
        { WireTcpCodecEcho(56) },
        { WireTcpCodecEcho(65536) },
        { WireUdpEcho(64) },
        { WireUdpWindow(64, 32) },
    )
