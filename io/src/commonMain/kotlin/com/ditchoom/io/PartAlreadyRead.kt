package com.ditchoom.io

import com.ditchoom.outcome.Rejected

/**
 * The whole of a message or of a stream was asked for, but an earlier read had taken a part of it, which its caller has or let go. What is
 * left alone is never answered as the whole. Nothing was read: go on piece by piece (`readEach`), or leave the rest.
 */
data object PartAlreadyRead : Rejected {
    override fun toString(): String = "Failure/Rejected/PartAlreadyRead"
}
