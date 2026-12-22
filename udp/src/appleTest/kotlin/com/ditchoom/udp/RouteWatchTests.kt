package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RouteWatchTests {
    private val wifi = (1L shl 32) or 12L
    private val cellular = (1L shl 32) or 17L

    @Test
    fun theFirstRouteHeardIsWhereTheLinkIsNotAChange() {
        assertFalse(RouteWatch().heard(wifi))
    }

    @Test
    fun theSameRouteHeardAgainIsNotAChange() {
        val watch = RouteWatch()
        watch.heard(wifi)
        assertFalse(watch.heard(wifi))
    }

    @Test
    fun anotherRouteIsAChangeOnceAndBackIsAnother() {
        val watch = RouteWatch()
        watch.heard(wifi)
        assertTrue(watch.heard(cellular))
        assertFalse(watch.heard(cellular))
        assertTrue(watch.heard(wifi))
    }
}
