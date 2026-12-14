package com.ditchoom.tcp

/**
 * The wall clock JSSE and Conscrypt stamp a session with: the JVM's own, in milliseconds. A session's creation time is
 * written by the TLS provider on that clock alone, so a resumption is told by comparing it with a reading of the same
 * clock; the injected `Clocks.wall` is not the one the provider used and cannot stand in. This file is one of the raw
 * platform readings `CoreDefaultsCheck` rule T lets read time (with `MonotonicNanos*`), for that comparison and nothing else.
 *
 * Certificate validity is the same case, and is left to the provider too: the JDK's PKIX trust manager reads this clock
 * inside the chain check, and the only seam to hand it a date is a replacement trust manager built on
 * `PKIXBuilderParameters.setDate`, which would replace the platform's endpoint-identity, algorithm-constraint and revocation
 * checks with ours.
 */
internal fun providerWallMillis(): Long = System.currentTimeMillis()
