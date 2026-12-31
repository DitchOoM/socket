package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.test.fail

/** The address [host] resolves to, where the test cannot go on without one. */
internal suspend fun resolved(
    host: Host,
    port: Port,
): SocketAddress = UdpSocket.resolve(host, port).value()

/** What the call made; the test fails with its refusal where it made nothing. */
internal fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("refused: $it") })

/** Why the call made nothing; the test fails where it did. */
internal fun <T> Outcome<T, Failure>.refusal(): Failure = fold({ fail("was not refused: $it") }, { it })
