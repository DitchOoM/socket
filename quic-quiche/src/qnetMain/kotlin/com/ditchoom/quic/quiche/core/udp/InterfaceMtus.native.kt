@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.cinterop.qnet.QN_MTU_RECORD
import com.ditchoom.quic.quiche.cinterop.qnet.qn_interface_mtus
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped

/** `getifaddrs`, with each interface's MTU from its link entry (Darwin) or `SIOCGIFMTU` (Linux), through `qnet`'s helper. */
internal actual fun scanInterfaceMtus(): List<InterfaceMtu> =
    memScoped {
        val records = allocArray<UByteVar>(MOST_ADDRESSES * QN_MTU_RECORD)
        val count = qn_interface_mtus(records, MOST_ADDRESSES)
        List(maxOf(count, 0)) { i ->
            val at = i * QN_MTU_RECORD

            fun byte(n: Int): Long = records[at + n].toLong()

            fun bigEndian(
                from: Int,
                bytes: Int,
            ): Long {
                var value = 0L
                for (n in from until from + bytes) value = (value shl 8) or byte(n)
                return value
            }
            val family = byte(0).toInt()
            val mtu = bigEndian(MTU_AT, 4).toInt()
            val address =
                if (family == 4) {
                    PathKey(4, 0, 0L, bigEndian(ADDRESS_AT, 4))
                } else {
                    PathKey(6, 0, bigEndian(ADDRESS_AT, 8), bigEndian(ADDRESS_AT + 8, 8))
                }
            InterfaceMtu(address, mtu, if (byte(1) == 1L) InterfaceReach.Loopback else InterfaceReach.LeavesHost)
        }
    }

/** Addresses read at most: a host with more answers its first ones. */
private const val MOST_ADDRESSES = 128
private const val MTU_AT = 4
private const val ADDRESS_AT = 8
