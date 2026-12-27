package com.ditchoom.io

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor

/**
 * The whole of a message or of a stream was asked for, but an earlier read had taken a part of it, which its caller has or let go. What is
 * left alone is never answered as the whole. Nothing was read: go on piece by piece (`readEach`), or leave the rest.
 */
@OptIn(ProtocolAuthor::class)
data object PartAlreadyRead : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/PartAlreadyRead"
}
