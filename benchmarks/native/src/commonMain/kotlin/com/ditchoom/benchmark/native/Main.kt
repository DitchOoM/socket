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
        { TcpBulk() },
        { TcpRoundTrip(64, Carries.Tls) },
        { TcpBulk(Carries.Tls) },
        { TlsHandshake() },
        { TcpTail(255, 60 * 1024) },
        { TcpTail(255, 64 * 1024) },
        { TcpTail(255, 60 * 1024, Carries.Tls) },
        { TcpTail(255, 1024) },
        { TcpRoundTrips(10, Carries.Plain) },
        { TcpRoundTrips(100, Carries.Plain) },
        { TcpRoundTrips(1000, Carries.Plain) },
        { TcpBulks(Bulk.Up, 1, Carries.Plain) },
        { TcpBulks(Bulk.Down, 1, Carries.Plain) },
        { TcpBulks(Bulk.Up, 100, Carries.Plain) },
        { TcpBulks(Bulk.Down, 100, Carries.Plain) },
        { TcpRoundTrips(10, Carries.Tls) },
        { TcpRoundTrips(100, Carries.Tls) },
        { TcpRoundTrips(1000, Carries.Tls) },
        { TcpBulks(Bulk.Up, 1, Carries.Tls) },
        { TcpBulks(Bulk.Down, 1, Carries.Tls) },
        { TcpBulks(Bulk.Up, 100, Carries.Tls) },
        { TcpBulks(Bulk.Down, 100, Carries.Tls) },
        { TcpCodecEcho(56) },
        { TcpCodecEcho(65536) },
        { UdpEcho(64) },
        { TcpUdpMixed(64) },
        { UdpEcho(64, "::1") },
        { TcpUdpMixed(64, "::1") },
        { LoopTurns() },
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
