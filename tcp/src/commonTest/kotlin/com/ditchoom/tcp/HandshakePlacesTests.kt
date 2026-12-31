package com.ditchoom.tcp

import com.ditchoom.address.IpAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Who gets a place among a TLS server's handshakes when all are taken ([HandshakePlaces]): 16 places, so an address's share is 2. */
class HandshakePlacesTests {
    private val told = ArrayList<Int>()
    private val places = HandshakePlaces<HandshakingClient>(16) { told += it }

    private fun client(address: Int) = HandshakingClient(ClientKey.v4(address))

    private fun placed(
        address: Int,
        says: HandshakingClient.() -> Unit,
    ) = client(address).also {
        assertSame(Admission.Placed, places.admit(it))
        it.says()
    }

    private val silent: HandshakingClient.() -> Unit = { waits() }
    private val spoken: HandshakingClient.() -> Unit = {
        waits()
        heard()
    }

    private fun assertMakesRoom(
        who: HandshakingClient,
        forA: HandshakingClient,
    ) {
        assertSame(who, assertIs<Admission.InPlaceOf<HandshakingClient>>(places.admit(forA)).turnedAway)
        assertTrue(who.wasTurnedAway())
        places.leave(who)
    }

    @Test
    fun theOldestSilentClientMakesRoomForOneOfItsOwnAddress() {
        placed(1, spoken)
        val oldest = placed(1, silent)
        val next = placed(1, silent)
        repeat(13) { placed(1, silent) }
        assertMakesRoom(oldest, client(1))
        assertMakesRoom(next, client(2))
    }

    @Test
    fun aClientThatHasSpokenMakesNoRoomForItsOwnAddress() {
        repeat(16) { placed(1, spoken) }
        assertSame(Admission.NoRoom, places.admit(client(1)))
    }

    @Test
    fun anAddressAboveItsShareMakesRoomForOneBelowIt() {
        val oldest = placed(1, spoken)
        repeat(15) { placed(1, spoken) }
        val second = client(2)
        assertMakesRoom(oldest, second)
        second.spoken()
        val third = client(2).also { assertIs<Admission.InPlaceOf<*>>(places.admit(it)) }
        third.spoken()
        // Address 2 has its share now, and what is left is as good as address 1's.
        assertSame(Admission.NoRoom, places.admit(client(2)))
    }

    @Test
    fun anAddressWithItsShareReplacesItsOwnSilentClient() {
        repeat(14) { placed(1, spoken) }
        val mine = placed(2, silent)
        placed(2, silent)
        assertMakesRoom(mine, client(2))
    }

    @Test
    fun withNoAddressAboveItsShareTheOldestSilentClientOfAllMakesRoom() {
        for (address in 0 until 7) repeat(2) { placed(address, spoken) }
        val oldest = placed(7, silent)
        placed(7, silent)
        assertMakesRoom(oldest, client(9))
        assertIs<Admission.InPlaceOf<*>>(places.admit(client(10)))
        assertSame(Admission.NoRoom, places.admit(client(11)), "everybody that is left has spoken, or was not asked yet")
    }

    @Test
    fun aFinishedHandshakeIsNeverTurnedAway() {
        repeat(16) { assertTrue(placed(1, silent).finished()) }
        assertSame(Admission.NoRoom, places.admit(client(2)))
    }

    @Test
    fun oneTurnedAwayDoesNotFinish() {
        val first = placed(1, silent)
        repeat(15) { placed(1, silent) }
        assertIs<Admission.InPlaceOf<*>>(places.admit(client(1)))
        assertFalse(first.finished())
    }

    /** Sockets that wait to be closed hold descriptors past the places: no more of them than one share. */
    @Test
    fun noMoreThanAShareIsOnItsWayOutAtOnce() {
        val all = List(16) { placed(1, silent) }
        repeat(2) { assertIs<Admission.InPlaceOf<*>>(places.admit(client(1))) }
        assertSame(Admission.NoRoom, places.admit(client(1)))
        places.leave(all[0])
        assertIs<Admission.InPlaceOf<*>>(places.admit(client(1)))
    }

    @Test
    fun aPlaceGivenBackIsTakenBeforeAnybodyIsTurnedAway() {
        val all = List(16) { placed(1, silent) }
        places.leave(all[5])
        assertSame(Admission.Placed, places.admit(client(1)))
        assertEquals(emptyList(), told)
    }

    /** 100 are turned away: a few words, and in all 100. */
    @Test
    fun aFloodIsToldInAFewWordsThatAddUp() {
        val all = List(16) { placed(1, spoken) }
        repeat(100) { assertSame(Admission.NoRoom, places.admit(client(1))) }
        assertEquals(listOf(1, 2, 4, 8, 16, 32), told)
        all.forEach { places.leave(it) }
        assertEquals(100, told.sum())
        assertEquals(7, told.size)
    }

    @Test
    fun theRestIsToldAsTheListenerEnds() {
        repeat(16) { placed(1, spoken) }
        repeat(2) { places.admit(client(1)) }
        assertEquals(listOf(1), told)
        places.ended()
        assertEquals(listOf(1, 1), told)
    }

    @Test
    fun anIpv6NetworkIsOneClientAndAMappedAddressItsIpv4One() {
        fun key(text: String) = ClientKey.of(IpAddress(text))
        assertEquals(key("2001:db8:1:2::1"), key("2001:db8:1:2:ffff::9"))
        assertNotEquals(key("2001:db8:1:2::1"), key("2001:db8:1:3::1"))
        assertEquals(key("192.0.2.7"), key("::ffff:192.0.2.7"))
        assertNotEquals(key("192.0.2.7"), key("192.0.2.8"))
        assertNotEquals(key("127.0.0.1"), key("::1"))
    }
}
