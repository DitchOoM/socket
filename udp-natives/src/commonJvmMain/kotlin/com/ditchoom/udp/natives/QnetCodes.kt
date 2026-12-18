@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

/**
 * The numbers of `qnet.h` the JVM engine uses, with the same names. A test compares each with its `#define` in the header, so a
 * constant that drifts from the C fails there and not on a wire.
 */
@InternalQnetApi
object QnetCodes {
    const val QN_EAGAIN = 1
    const val QN_EMSGSIZE = 2
    const val QN_ENETUNREACH = 3
    const val QN_EHOSTUNREACH = 4
    const val QN_ECONNREFUSED = 5
    const val QN_ENOBUFS = 6
    const val QN_EACCES = 7
    const val QN_EBADF = 8
    const val QN_EIO = 9
    const val QN_EADDRINUSE = 10
    const val QN_EADDRNOTAVAIL = 11
    const val QN_EAFNOSUPPORT = 12
    const val QN_ENOMEM = 13
    const val QN_EINVAL = 14
    const val QN_ENOPROTOOPT = 15
    const val QN_ENOSYS = 16
    const val QN_EPERM = 17
    const val QN_EPIPE = 18
    const val QN_EUNPINNABLE = 19
    const val QN_EPINREFUSED = 20
    const val QN_EMFILE = 21
    const val QN_ENFILE = 22
    const val QN_CAUSE_SHIFT = 8

    const val QN_WAIT_FOREVER = 0
    const val QN_WAIT_TIMED = 1
    const val QN_WAIT_NOW = 2
    const val QN_READABLE = 1
    const val QN_WRITABLE = 2
    const val QN_WOKEN = 1

    const val QN_IO_ONE = 0
    const val QN_IO_MULTI = 1
    const val QN_IO_SEGMENT = 2
    const val QN_SOURCE_SHIFT = 8
    const val QN_SOURCE_NAMED = 0
    const val QN_SOURCE_BOUND = 1
    const val QN_SOURCE_CONNECTED = 2
    const val QN_SEND_ECN = 1 shl 16
    const val QN_SEND_ECN_MAPPED = 1 shl 17
    const val QN_RECV_OUTCOME_MASK = 0xff
    const val QN_RECV_ECN_SHIFT = 8
    const val QN_RECV_ECN_REPORTED = 1 shl 10

    const val QN_CAP_SEGMENTS_SHIFT = 8
    const val QN_CAP_MULTI = 1
    const val QN_CAP_GSO = 2
    const val QN_CAP_GRO = 4
    const val QN_CAP_PRIVATE = 8
    const val QN_CAP_SIBLINGS = 16
    const val QN_CAP_DARWIN = 32

    const val QN_SPEC_BIND = 0
    const val QN_SPEC_PEER = 24
    const val QN_SPEC_RCVBUF = 48
    const val QN_SPEC_SNDBUF = 52
    const val QN_SPEC_GRANTED_RCV = 56
    const val QN_SPEC_GRANTED_SND = 60
    const val QN_SPEC_LOCAL = 64
    const val QN_SPEC_NET = 88
    const val QN_SPEC_SHARE = 96
    const val QN_SHARE_NONE = 0
    const val QN_SHARE_ADDRESS = 1
    const val QN_SPEC_BYTES = 104

    const val QN_SEND_RECORD = 56
    const val QN_SEND_SOURCE = 32
    const val QN_RECV_RECORD = 64
    const val QN_RECV_OUTCOME = 12
    const val QN_RECV_DEST = 40
    const val QN_RECV_TRUNCATED = 1

    const val QN_GRO_MAX_DATAGRAMS = 64

    const val QN_RESULT_SEGMENT_REFUSED = 1L shl 48
    const val QN_RESULT_BACKLOG = 1L shl 49
}
