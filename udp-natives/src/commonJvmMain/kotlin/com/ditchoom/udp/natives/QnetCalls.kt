@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

/**
 * The `qn_*` calls of `libditchoom_qnet` (`src/qnet/qnet.h`) as one interface, whichever binding carries them: [JniQnetCalls] on JDK 17 to
 * 21 and Android, `FfmQnetCalls` on JDK 21 and newer (the multi-release jar shadows [qnetCallsOfThisRuntime]). Integers only, as the C
 * functions take them; a negative result is a negated `QN_E*` code ([QnetCodes]). Get one with [qnetCallsOfThisRuntime].
 */
@InternalQnetApi
interface QnetCalls {
    /** The binding that carries these calls. */
    val binding: QnetBinding

    fun pollerOpen(capacity: Int): Long

    fun pollerAdd(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int

    fun pollerModify(
        poller: Long,
        fd: Int,
        token: Int,
        writable: Int,
    ): Int

    fun pollerRemove(
        poller: Long,
        fd: Int,
    ): Int

    /** `count shl 1 or woken`, or a negated code. */
    fun pollerWait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int

    /** `token shl 2 or bits` of the [index]th ready socket of the last wait. */
    fun pollerReadyAt(
        poller: Long,
        index: Int,
    ): Int

    fun pollerWake(poller: Long): Int

    fun pollerClose(poller: Long)

    /** The fingerprint of the spec block's layout the library was built with. */
    fun specLayout(): Int

    /** Opens the socket the spec block at [spec] describes; the descriptor, or a negated code. */
    fun udpOpenSocket(spec: Long): Int

    /** `QN_CAP_*` bits, and the GSO segment ceiling shifted 8 bits up. */
    fun udpCapabilities(fd: Int): Int

    /** 1 on, 0 this platform has no `UDP_GRO`, a negated code when refused. */
    fun udpSetGro(fd: Int): Int

    /** 0 when DF is set on the socket's datagrams, else a negated code. [family] is the socket's, 4 or 6. */
    fun udpSetDontFragment(
        fd: Int,
        family: Int,
    ): Int

    /** Sets one option (`QN_OPTION_*`) of an open socket of [family] 4 or 6: 0, or a negated code. */
    fun udpSetOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int

    /** Joins or leaves ([change], `QN_GROUP_*`) the group whose address record is at [group] on interface [via] (0: any), from the sender at [source] or any (0). */
    fun udpGroup(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int

    /** Reads the host's interface table into [capacity] records of `QN_MTU_RECORD` at [out]: how many there are, more than [capacity] too, or a negated code. */
    fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int

    /** Datagrams taken in the low 32 bits, the refusal that stopped the batch in bits 32..47, flags above. */
    fun udpSend(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long

    /** Datagrams received in the low 32 bits, the refusal that stopped the receive in bits 32..47. */
    fun udpRecv(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    /** [udpRecv] for a socket whose `UDP_GRO` is on. */
    fun udpRecvCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    /** The socket's pending error (0 for none), or a negated code when the descriptor is no longer a socket. */
    fun udpError(fd: Int): Int

    fun fdBudget(): Int

    fun hostHas(record: Long): Int

    fun close(fd: Int): Int

    /** The text of errno [err] in this process's libc and locale, written NUL-terminated at [out] (room for [capacity] bytes): its length, or a negated `QN_E*` code. */
    fun strerror(
        err: Int,
        out: Long,
        capacity: Int,
    ): Int
}

/** How a process reaches `qnet`. */
@InternalQnetApi
enum class QnetBinding { Jni, Ffm }

/** [QnetCalls] over [JniQnet]. */
internal class JniQnetCalls private constructor() : QnetCalls {
    override val binding: QnetBinding get() = QnetBinding.Jni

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

    override fun udpSetOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int = JniQnet.udpSetOption(fd, family, option, value)

    override fun udpGroup(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int = JniQnet.udpGroup(fd, change, group, source, via)

    override fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int = JniQnet.interfaceMtus(out, capacity)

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

    override fun strerror(
        err: Int,
        out: Long,
        capacity: Int,
    ): Int = JniQnet.strerror(err, out, capacity)

    companion object {
        /** The JNI calls, once the library is loaded and checked. @throws QnetLoadRefusal when it cannot be. */
        fun load(): JniQnetCalls {
            QnetLibrary.jni()
            return JniQnetCalls()
        }
    }
}
