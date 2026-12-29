package com.ditchoom.udp.natives

/**
 * `libditchoom_qnet` over JNI (`src/qnet/qnet_jni.c`): JDK 17 to 21 and Android. Integers only, as the C functions take
 * them; a negative result is a negated `QN_E*` code. Every method is bound by `RegisterNatives` when the library loads,
 * so a name or descriptor that disagrees with `qnet_jni.c`'s table is reported by [QnetLibrary.jni] and not found at a call.
 * Reach it through [QnetLibrary.jni]: a call before the library loaded has nothing to run.
 */
@InternalQnetApi
object JniQnet {
    /** The natives the library could not bind to a declaration here, comma separated; empty when every one bound. */
    @JvmStatic external fun loadReport(): String

    /** `QN_ABI_VERSION` of the library. */
    @JvmStatic external fun abiVersion(): Int

    @JvmStatic external fun pollerOpen(capacity: Int): Long

    @JvmStatic external fun pollerAdd(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int

    @JvmStatic external fun pollerModify(
        poller: Long,
        fd: Int,
        token: Int,
        watch: Int,
    ): Int

    @JvmStatic external fun pollerRemove(
        poller: Long,
        fd: Int,
    ): Int

    @JvmStatic external fun pollerWait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int

    @JvmStatic external fun pollerReadyAt(
        poller: Long,
        index: Int,
    ): Int

    @JvmStatic external fun pollerWake(poller: Long): Int

    @JvmStatic external fun pollerClose(poller: Long)

    @JvmStatic external fun specLayout(): Int

    @JvmStatic external fun udpOpenSocket(spec: Long): Int

    @JvmStatic external fun udpCapabilities(fd: Int): Int

    /** The unbound `DatagramChannel` [channel] on the interface numbered [index] and on no other: 0, or a negated code. */
    @JvmStatic external fun channelOnInterface(
        channel: Any,
        index: Int,
    ): Int

    @JvmStatic external fun udpSetGro(fd: Int): Int

    @JvmStatic external fun udpSetDontFragment(
        fd: Int,
        family: Int,
    ): Int

    @JvmStatic external fun udpSetOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int

    @JvmStatic external fun udpGroup(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int

    @JvmStatic external fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int

    @JvmStatic external fun udpSend(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long

    @JvmStatic external fun udpRecv(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    @JvmStatic external fun udpRecvCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    @JvmStatic external fun udpError(fd: Int): Int

    @JvmStatic external fun fdBudget(): Int

    @JvmStatic external fun hostHas(record: Long): Int

    @JvmStatic external fun strerror(
        err: Int,
        out: Long,
        capacity: Int,
    ): Int

    @JvmStatic external fun close(fd: Int): Int
}
