@file:OptIn(InternalQnetApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.JniQnet
import com.ditchoom.udp.natives.QnetLibrary
import com.ditchoom.udp.natives.QnetLoadRefusal

/**
 * [NetShim] over JNI ([JniQnet], `qnet_jni.c` in `libditchoom_qnet`, which `:udp-natives` ships): JDK 17–21 and Android. Each call
 * is the one call of [JniQnet] it names.
 */
internal object JniNetShim : NetShim {
    init {
        try {
            QnetLibrary.jni()
        } catch (absent: QnetLoadRefusal.LibraryAbsent) {
            // The refusal that names the quic-quiche-natives artifact to add, which brings the library of its host.
            throw QuicRefusedException(HostNatives.ofThisJvm().missingNatives)
        }
    }

    override val binding: NetBinding get() = NetBinding.Jni

    override fun pollerOpen(capacity: Int): Long = JniQnet.pollerOpen(capacity)

    override fun pollerAdd(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int = JniQnet.pollerAdd(poller, fd, token)

    override fun pollerModify(
        poller: Long,
        fd: Int,
        token: Int,
        writable: Int,
    ): Int = JniQnet.pollerModify(poller, fd, token, writable)

    override fun pollerRemove(
        poller: Long,
        fd: Int,
    ): Int = JniQnet.pollerRemove(poller, fd)

    override fun pollerWait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int = JniQnet.pollerWait(poller, mode, nanos)

    override fun pollerReadyAt(
        poller: Long,
        index: Int,
    ): Int = JniQnet.pollerReadyAt(poller, index)

    override fun pollerWake(poller: Long): Int = JniQnet.pollerWake(poller)

    override fun pollerClose(poller: Long) = JniQnet.pollerClose(poller)

    override fun specLayout(): Int = JniQnet.specLayout()

    override fun udpOpenSocket(spec: Long): Int = JniQnet.udpOpenSocket(spec)

    override fun udpCapabilities(fd: Int): Int = JniQnet.udpCapabilities(fd)

    override fun udpSetGro(fd: Int): Int = JniQnet.udpSetGro(fd)

    override fun udpSetDontFragment(
        fd: Int,
        family: Int,
    ): Int = JniQnet.udpSetDontFragment(fd, family)

    override fun udpSend(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long = JniQnet.udpSend(fd, family, mode, base, stride, records, count, segments)

    override fun udpRecv(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = JniQnet.udpRecv(fd, mode, records, count, size)

    override fun udpRecvCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = JniQnet.udpRecvCoalesced(fd, records, count, size)

    override fun udpError(fd: Int): Int = JniQnet.udpError(fd)

    override fun fdBudget(): Int = JniQnet.fdBudget()

    override fun hostHas(record: Long): Int = JniQnet.hostHas(record)

    override fun close(fd: Int): Int = JniQnet.close(fd)
}
