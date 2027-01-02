package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.CloseCode
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseText
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.CloseWords
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** The longest limit a graceful close is given: a longer one is this long. */
private val LONGEST_LIMIT = 365.days

/** [within] as a graceful close's limit. */
internal fun limitOf(within: Duration): Long = within.coerceIn(Duration.ZERO, LONGEST_LIMIT).inWholeNanoseconds

/**
 * What an application's own close tells the peer: always an application's code, never one of QUIC's. A code outside 0 to 2^62 - 1 is refused
 * here with `CodeOutOfRange`, before anything is sent.
 */
internal fun appWords(code: CloseCode) = CloseWords(QuicError.ApplicationError(QuicAppErrorCode.from(code).value), "")

/** [appWords] with the text beside the code; the text is read now, before the caller may leave. */
internal fun appWords(
    code: CloseCode,
    text: QuicCloseText,
) = CloseWords(QuicError.ApplicationError(QuicAppErrorCode.from(code).value), text.text())
