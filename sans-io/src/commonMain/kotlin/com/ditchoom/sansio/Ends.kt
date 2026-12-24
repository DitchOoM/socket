package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable

/**
 * How a stream over a link ends when the link came to [this]: the [End] itself, or an [End.Lost] that has the failure as its cause, for a
 * link that was never made or a file whose read failed. The one place that makes an [End] of a failure, so none loses its cause on the way.
 */
@ExperimentalSansIoApi
public fun Failure.asEnd(kind: LossKind = LossKind.Other): End =
    when (this) {
        is End -> this
        is Unavailable -> End.Lost(kind, LossCause.Failed(this))
        is Rejected -> End.Lost(kind, LossCause.Failed(this))
    }

/**
 * The text a peer sent, UTF-8 in [utf8] from position to limit, as a bounded, owned [PeerReason]; [utf8] is not
 * consumed. A peer's text is untrusted: what is not well-formed reads as U+FFFD, one per maximal bad subpart
 * (Unicode §3.9), so a diagnostic never throws.
 */
@ExperimentalSansIoApi
public fun peerReasonOf(utf8: ReadBuffer): PeerReason = utf8.viewed { reasonOf(it) }

private fun reasonOf(view: ReadBuffer): PeerReason {
    val n = view.remaining()
    val out = StringBuilder(n)
    var i = 0
    while (i < n) {
        val b0 = view[i].toInt() and 0xFF
        if (b0 < 0x80) {
            out.append(b0.toChar())
            i++
            continue
        }
        // The sequence's length, its first value bits, and the range its second octet must fall in.
        val (len, lo, hi) =
            when (b0) {
                in 0xC2..0xDF -> Triple(2, 0x80, 0xBF)
                0xE0 -> Triple(3, 0xA0, 0xBF)
                in 0xE1..0xEC, 0xEE, 0xEF -> Triple(3, 0x80, 0xBF)
                0xED -> Triple(3, 0x80, 0x9F)
                0xF0 -> Triple(4, 0x90, 0xBF)
                in 0xF1..0xF3 -> Triple(4, 0x80, 0xBF)
                0xF4 -> Triple(4, 0x80, 0x8F)
                else -> Triple(0, 0, 0)
            }
        var cp = b0 and (0x7F shr len)
        var k = 1
        while (k < len && i + k < n) {
            val b = view[i + k].toInt() and 0xFF
            if (b < (if (k == 1) lo else 0x80) || b > (if (k == 1) hi else 0xBF)) break
            cp = (cp shl 6) or (b and 0x3F)
            k++
        }
        if (len == 0 || k < len) {
            out.append('\uFFFD')
            i += maxOf(1, k)
            continue
        }
        if (cp >= 0x10000) {
            out.append((0xD800 + ((cp - 0x10000) shr 10)).toChar())
            out.append((0xDC00 + ((cp - 0x10000) and 0x3FF)).toChar())
        } else {
            out.append(cp.toChar())
        }
        i += len
    }
    return PeerReason.of(out.toString())
}
