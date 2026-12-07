package com.ditchoom.socket

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * [HalfCloseTests] on the plain-NIO sockets: blocking and selector clients, and connections both NIO servers accept. The
 * selector client and the selector server's connections are seats on the shared owned loops (SeatClientSocket): their
 * FIN waits for every write to finish, and a peer's FIN ends their reads while their writes go on.
 */
class NioHalfCloseTests {
    private var savedAsync = true
    private var savedBlocking = false

    @BeforeTest
    fun save() {
        savedAsync = useAsyncChannels
        savedBlocking = useNioBlocking
    }

    @AfterTest
    fun restore() {
        useAsyncChannels = savedAsync
        useNioBlocking = savedBlocking
    }

    @Test
    fun aBlockingClientEndsItsDirectionAndReadsOn() {
        client(blocking = true)
        HalfCloseTests().aClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd()
    }

    @Test
    fun aBlockingTlsClientEndsItsDirectionAndReadsOn() {
        client(blocking = true)
        HalfCloseTests().aTlsClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd()
    }

    @Test
    fun aSelectorClientEndsItsDirectionAndReadsOn() {
        client(blocking = false)
        HalfCloseTests().aClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd()
    }

    @Test
    fun aSelectorTlsClientEndsItsDirectionAndReadsOn() {
        client(blocking = false)
        HalfCloseTests().aTlsClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd()
    }

    @Test
    fun aConnectionTheSelectorServerAcceptedEndsItsDirectionAndReadsOn() =
        HalfCloseTests()
            .apply { newServer = { serverSocketFor(TransportConfig(), ServerBacking.NioSelector) } }
            .anAcceptedConnectionThatEndsItsDirectionReadsWhatTheClientWritesAfterReadingThatEnd()

    @Test
    fun aConnectionTheBlockingServerAcceptedEndsItsDirectionAndReadsOn() =
        HalfCloseTests()
            .apply { newServer = { serverSocketFor(TransportConfig(), ServerBacking.NioBlocking) } }
            .anAcceptedConnectionThatEndsItsDirectionReadsWhatTheClientWritesAfterReadingThatEnd()

    private fun client(blocking: Boolean) {
        useAsyncChannels = false
        useNioBlocking = blocking
    }
}
