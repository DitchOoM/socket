package com.ditchoom.io.loop.uring

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The ring is released when the open-socket count reaches zero, so a count lower than the sockets really open lets the ring
 * go under a socket that still uses it. A socket's close is asked more than once in the wild (a close racing the end of a
 * connect, a close after a failed open); each ask must change the count once at most.
 */
class IoUringSocketCountTests {
    /** One socket closed twice leaves the other counted. */
    @Test
    fun aSecondCloseOfOneSocketLeavesTheOtherSocketsCounted() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val closedTwice = IoUringManager.onSocketOpened()
            val stillOpen = IoUringManager.onSocketOpened()
            try {
                closedTwice.close()
                closedTwice.close()
                assertEquals(1, IoUringManager.activeSockets, "the double close counted the other socket closed too")
            } finally {
                stillOpen.close()
                IoUringManager.cleanup()
            }
            assertEquals(0, IoUringManager.activeSockets)
        }

    /** The count does not drift under repeated double closes: it is the sockets still open, however many closes were asked. */
    @Test
    fun repeatedDoubleClosesDoNotDriftTheCount() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val survivor = IoUringManager.onSocketOpened()
            try {
                repeat(REPEATS) {
                    val seat = IoUringManager.onSocketOpened()
                    seat.close()
                    seat.close()
                    assertEquals(1, IoUringManager.activeSockets, "after double close number ${it + 1} only the survivor is open")
                }
            } finally {
                survivor.close()
                IoUringManager.cleanup()
            }
            assertEquals(0, IoUringManager.activeSockets)
        }

    private companion object {
        const val REPEATS = 5
    }
}
