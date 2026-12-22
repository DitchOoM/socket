@file:OptIn(InternalQnetApi::class)
@file:Suppress("unused") // Loaded at runtime via multi-release JAR

package com.ditchoom.udp.natives

/** [QnetCalls] over the FFM downcalls of [FfmQnet]: `static final` handles, integers and addresses as `int` and `long`. */
internal class FfmQnetCalls private constructor(
    /** Witness that [FfmQnet] is open and checked. */
    private val calls: FfmQnet,
) : QnetCalls {
    override val binding: QnetBinding get() = QnetBinding.Ffm

    override fun pollerOpen(capacity: Int): Long = FfmQnet.hPollerOpen.invokeExact(capacity) as Long

    override fun pollerAdd(
        poller: Long,
        fd: Int,
        token: Int,
    ): Int = FfmQnet.hPollerAdd.invokeExact(poller, fd, token) as Int

    override fun pollerModify(
        poller: Long,
        fd: Int,
        token: Int,
        writable: Int,
    ): Int = FfmQnet.hPollerModify.invokeExact(poller, fd, token, writable) as Int

    override fun pollerRemove(
        poller: Long,
        fd: Int,
    ): Int = FfmQnet.hPollerRemove.invokeExact(poller, fd) as Int

    override fun pollerWait(
        poller: Long,
        mode: Int,
        nanos: Long,
    ): Int = FfmQnet.hPollerWait.invokeExact(poller, mode, nanos) as Int

    override fun pollerReadyAt(
        poller: Long,
        index: Int,
    ): Int = FfmQnet.hPollerReadyAt.invokeExact(poller, index) as Int

    override fun pollerWake(poller: Long): Int = FfmQnet.hPollerWake.invokeExact(poller) as Int

    override fun pollerClose(poller: Long) {
        FfmQnet.hPollerClose.invokeExact(poller)
    }

    override fun specLayout(): Int = FfmQnet.hSpecLayout.invokeExact() as Int

    override fun udpOpenSocket(spec: Long): Int = FfmQnet.hUdpOpenSocket.invokeExact(spec) as Int

    override fun udpCapabilities(fd: Int): Int = FfmQnet.hUdpCapabilities.invokeExact(fd) as Int

    override fun udpSetGro(fd: Int): Int = FfmQnet.hUdpSetGro.invokeExact(fd) as Int

    override fun udpSetDontFragment(
        fd: Int,
        family: Int,
    ): Int = FfmQnet.hUdpSetDontFragment.invokeExact(fd, family) as Int

    override fun udpSetOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int = FfmQnet.hUdpSetOption.invokeExact(fd, family, option, value) as Int

    override fun udpGroup(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int = FfmQnet.hUdpGroup.invokeExact(fd, change, group, source, via) as Int

    override fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int = FfmQnet.hInterfaceMtus.invokeExact(out, capacity) as Int

    override fun udpSend(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long = FfmQnet.hUdpSend.invokeExact(fd, family, mode, base, stride, records, count, segments) as Long

    override fun udpRecv(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = FfmQnet.hUdpRecv.invokeExact(fd, mode, records, count, size) as Long

    override fun udpRecvCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = FfmQnet.hUdpRecvCoalesced.invokeExact(fd, records, count, size) as Long

    override fun udpError(fd: Int): Int = FfmQnet.hUdpError.invokeExact(fd) as Int

    override fun fdBudget(): Int = FfmQnet.hFdBudget.invokeExact() as Int

    override fun hostHas(record: Long): Int = FfmQnet.hHostHas.invokeExact(record) as Int

    override fun close(fd: Int): Int = FfmQnet.hClose.invokeExact(fd) as Int

    override fun strerror(
        err: Int,
        out: Long,
        capacity: Int,
    ): Int = FfmQnet.hStrerror.invokeExact(err, out, capacity) as Int

    companion object {
        /** The FFM calls, once the library is opened and checked. @throws QnetLoadRefusal when it cannot be. */
        fun create(): FfmQnetCalls = FfmQnetCalls(openFfmQnet())
    }
}
