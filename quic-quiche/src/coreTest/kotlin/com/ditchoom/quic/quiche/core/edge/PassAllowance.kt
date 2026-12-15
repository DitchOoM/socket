package com.ditchoom.quic.quiche.core.edge

/**
 * What a virtual-time run may spend in loop passes: a floor, a rate over the virtual time that passed, and a share per
 * datagram that crossed. Work that is due makes progress, so passes follow the datagrams and the wakes of a quiet
 * connection, a few a second; a wake that stays due makes thousands a second with nothing crossing, and fails the run at once.
 */
internal class PassAllowance(
    private val floor: Long,
    private val perSecond: Long,
    private val perDatagram: Long,
) {
    fun allowed(
        virtualNanos: Long,
        datagrams: Long,
    ): Long = floor + perSecond * virtualNanos / NANOS_PER_SECOND + perDatagram * datagrams

    fun describe(): String = "$floor + $perSecond per virtual second + $perDatagram per datagram"

    companion object {
        /** Each pair loop pass counts; every settle makes eight of them and a datagram needs about one settle. */
        val PAIR = PassAllowance(floor = 200, perSecond = 200, perDatagram = 16)

        /** Each pass of the replay's loop of virtual time counts one. */
        val REPLAY = PassAllowance(floor = 100, perSecond = 100, perDatagram = 1)

        private const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
