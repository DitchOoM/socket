package com.ditchoom.quic.quiche.core.path

/** What a client does without its carrying socket. */
internal enum class SocketLoss {
    /** It asks for another and lives on, bounded by its idle timeout. */
    Replacing,

    /** A second socket was being probed already: quiche carries on it from now on, its path still being validated. */
    CarriedOn,
}

/** Whether a held move may go this serve. */
internal enum class HoldTurn { Runs, Rests }
