@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.peerKeyOf
import com.ditchoom.udp.qnet.QN_MTU_BYTES
import com.ditchoom.udp.qnet.QN_MTU_LOOPBACK
import com.ditchoom.udp.qnet.QN_MTU_RECORD
import com.ditchoom.udp.qnet.qn_interface_mtus
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong

/** `getifaddrs`, with each interface's MTU from its link entry (Darwin) or `SIOCGIFMTU` (Linux), through `qnet`. */
internal actual fun scanInterfaceMtus(): List<InterfaceMtu> =
    memScoped {
        // Longs, so that a record's halves of the address are aligned: every offset of theirs is a multiple of eight.
        val longs = allocArray<LongVar>(MOST_ADDRESSES * QN_MTU_RECORD / Long.SIZE_BYTES)
        val ints = longs.reinterpret<IntVar>()
        val there = qn_interface_mtus(longs.toLong(), MOST_ADDRESSES)
        List(there.coerceIn(0, MOST_ADDRESSES)) { i ->
            val at = i * QN_MTU_RECORD
            InterfaceMtu(
                peerKeyOf(ints[at / 4], 0, longs[(at + ADDRESS_HI) / 8], longs[(at + ADDRESS_LO) / 8]),
                ints[(at + QN_MTU_BYTES) / 4],
                if (ints[(at + QN_MTU_LOOPBACK) / 4] == 1) InterfaceReach.Loopback else InterfaceReach.LeavesHost,
            )
        }
    }

/** Addresses read at most: a host with more answers its first ones. */
private const val MOST_ADDRESSES = 128
private const val ADDRESS_HI = 8
private const val ADDRESS_LO = 16
