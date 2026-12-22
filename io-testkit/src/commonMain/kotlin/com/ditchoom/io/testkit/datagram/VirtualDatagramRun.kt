@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

const val MS: Long = 1_000_000L

/**
 * Drives hosts over a [VirtualDatagramNet] on its manual clock: turn every host until a pass moves nothing (what one sends
 * is what another reads in the same instant), then jump to the earliest of the machines' wakes and the next delivery. No
 * sleep, no thread, no machine speed: the same run gives the same trace. Answers whether [done] held before nothing was left to do or
 * [limit] passed.
 */
fun VirtualDatagramNet.run(
    hosts: List<DatagramHost>,
    limit: Nanos = Nanos(600_000 * MS),
    impaired: List<ImpairedLink> = emptyList(),
    beforeTurn: (Nanos) -> Unit = {},
    done: () -> Boolean,
): Boolean {
    var guard = 0
    while (guard++ < 1_000_000) {
        beforeTurn(now)
        var wake = nextDelivery()
        var moved = true
        var passes = 0
        while (moved && passes++ < 100) {
            val before = takenCount + impaired.sumOf { it.sent }
            for (link in impaired) link.release(now)
            for (host in hosts) wake = wake.earlier(host.turn(now))
            for (link in impaired) link.release(now)
            moved = takenCount + impaired.sumOf { it.sent } != before
        }
        if (done()) return true
        wake = wake.earlier(nextDelivery())
        for (link in impaired) wake = wake.earlier(link.nextRelease())
        if (wake.isIdle) return done()
        val at = wake.fold({ now }, { it })
        if (at.raw > limit.raw) return done()
        advanceTo(if (at.raw < now.raw) now else at)
    }
    return done() // never settled within the guard
}
