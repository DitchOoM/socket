package com.ditchoom.udp

/**
 * The numbers of `qnet.h` the datagram link uses, with the header's names less their prefix: the one table the JVM, Android and
 * Kotlin/Native read and write its blocks by. [LAYOUT] is compared with the library's own before a socket is opened, and a test on each
 * side compares every number with the header.
 */
internal object Qn {
    const val EAGAIN = 1
    const val EMSGSIZE = 2
    const val ENETUNREACH = 3
    const val EHOSTUNREACH = 4
    const val ECONNREFUSED = 5
    const val ENOBUFS = 6
    const val EACCES = 7
    const val EBADF = 8
    const val EIO = 9
    const val EADDRINUSE = 10
    const val EADDRNOTAVAIL = 11
    const val EAFNOSUPPORT = 12
    const val ENOMEM = 13
    const val EINVAL = 14
    const val ENOPROTOOPT = 15
    const val ENOSYS = 16
    const val EPERM = 17
    const val EPIPE = 18
    const val EUNPINNABLE = 19
    const val EPINREFUSED = 20
    const val EMFILE = 21
    const val ENFILE = 22
    const val ENODEV = 23
    const val EPROTO = 24
    const val EABORTED = 25
    const val CAUSE_SHIFT = 8

    /** An error with no code of its own: the system's errno added to this. */
    const val OS = 1024

    const val IO_ONE = 0
    const val IO_MULTI = 1
    const val IO_SEGMENT = 2
    const val SOURCE_SHIFT = 8
    const val SOURCE_NAMED = 0
    const val SOURCE_BOUND = 1
    const val SOURCE_CONNECTED = 2
    const val SEND_OPTIONS = 1 shl 16
    const val SEND_MAPPED = 1 shl 17
    const val RECV_OUTCOME_MASK = 0xff
    const val RECV_ECN_SHIFT = 8
    const val RECV_ECN_REPORTED = 1 shl 10
    const val RECV_TRUNCATED = 1

    const val CAP_SEGMENTS_SHIFT = 8
    const val CAP_MULTI = 1
    const val CAP_GSO = 2
    const val CAP_GRO = 4

    /** What a poller reports a socket for. */
    const val WATCH_READ = 0
    const val WATCH_BOTH = 1
    const val WATCH_WRITE = 2
    const val CAP_PRIVATE = 8
    const val CAP_DARWIN = 32

    const val ADDRESS_BYTES = 28
    const val ADDRESS_SCOPE = 24

    const val SPEC_BIND = 0
    const val SPEC_SHARE = 28
    const val SPEC_PEER = 32
    const val SPEC_STACK = 60
    const val SPEC_LOCAL = 64
    const val SPEC_TELL = 92
    const val SPEC_NET = 96
    const val SPEC_RCVBUF = 104
    const val SPEC_SNDBUF = 108
    const val SPEC_GRANTED_RCV = 112
    const val SPEC_GRANTED_SND = 116
    const val SPEC_BYTES = 120

    const val SHARE_NONE = 0
    const val SHARE_GROUP = 2
    const val SHARE_GROUP_PORT = 3
    const val STACK_DUAL = 0
    const val STACK_ONLY = 1
    const val TELL_ARRIVAL = 1
    const val TELL_MARK = 2
    const val TELL_HOPS = 4

    const val SEND_RECORD = 72
    const val SEND_TOS = 4
    const val SEND_TARGET = 8
    const val SEND_VIA = 36
    const val SEND_SOURCE = 40
    const val SEND_ASKS = 68
    const val ASK_FRAGMENT_SHIFT = 16
    const val FRAGMENT_FORBIDDEN = 1
    const val FRAGMENT_ALLOWED = 2

    const val RECV_RECORD = 80
    const val RECV_LENGTH = 8
    const val RECV_OUTCOME = 12
    const val RECV_FROM = 16
    const val RECV_VIA = 44
    const val RECV_DEST = 48
    const val RECV_HOPS = 76

    const val GRO_MAX_DATAGRAMS = 64

    const val OPTION_HOPS = 1
    const val OPTION_GROUP_LOOP = 2
    const val GROUP_LEAVE = 0
    const val GROUP_JOIN = 1

    const val RESULT_SEGMENT_REFUSED = 1L shl 48
    const val RESULT_BACKLOG = 1L shl 49

    const val MTU_BYTES = 28
    const val MTU_LOOPBACK = 32
    const val MTU_RECORD = 40

    /** The offsets above folded as `qn_spec_layout()` folds the header's: in the order of `QN_LAYOUT`, `h * 31 + offset` from zero. */
    val LAYOUT: Int =
        intArrayOf(
            ADDRESS_BYTES,
            ADDRESS_SCOPE,
            SPEC_BIND,
            SPEC_SHARE,
            SPEC_PEER,
            SPEC_STACK,
            SPEC_LOCAL,
            SPEC_TELL,
            SPEC_NET,
            SPEC_RCVBUF,
            SPEC_SNDBUF,
            SPEC_GRANTED_RCV,
            SPEC_GRANTED_SND,
            SPEC_BYTES,
            SEND_RECORD,
            SEND_TOS,
            SEND_TARGET,
            SEND_VIA,
            SEND_SOURCE,
            SEND_ASKS,
            RECV_RECORD,
            RECV_LENGTH,
            RECV_OUTCOME,
            RECV_FROM,
            RECV_VIA,
            RECV_DEST,
            RECV_HOPS,
            MTU_BYTES,
            MTU_LOOPBACK,
            MTU_RECORD,
        ).fold(0) { h, offset -> h * 31 + offset }
}

/** The `qn_*` calls a datagram link makes, whichever binding carries them: integers only, a negative result is a negated `QN_E*` code. */
internal interface QnetSocketCalls {
    fun layout(): Int

    fun openSocket(spec: Long): Int

    fun capabilities(fd: Int): Int

    fun setGro(fd: Int): Int

    fun setDontFragment(
        fd: Int,
        family: Int,
    ): Int

    fun setOption(
        fd: Int,
        family: Int,
        option: Int,
        value: Int,
    ): Int

    fun group(
        fd: Int,
        change: Int,
        group: Long,
        source: Long,
        via: Int,
    ): Int

    fun interfaceMtus(
        out: Long,
        capacity: Int,
    ): Int

    fun send(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long

    fun receive(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    fun receiveCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long

    fun close(fd: Int): Int
}
