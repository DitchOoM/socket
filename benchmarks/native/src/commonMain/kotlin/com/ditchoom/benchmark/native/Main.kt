package com.ditchoom.benchmark.native

internal val ALL: List<() -> Bench> =
    listOf(
        { QuicLongLived(64) },
        { QuicLongLived(1024) },
        { QuicStreamPerRequest() },
        { QuicBulk() },
        { TcpRoundTrip(64) },
        { TcpBurst() },
    )

internal fun names(): List<String> = ALL.map { it().name }
