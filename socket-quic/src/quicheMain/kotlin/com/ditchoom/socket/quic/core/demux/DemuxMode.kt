package com.ditchoom.socket.quic.core.demux

/** Whether an Initial that would start a handshake is held for later or started now. */
internal enum class DemuxMode {
    /** The loop is reading its socket: nothing slow is done until the read is over. */
    Receiving,

    /** The loop is starting handshakes from the backlog. */
    Admitting,
}
