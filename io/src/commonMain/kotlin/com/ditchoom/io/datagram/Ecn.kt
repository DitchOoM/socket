package com.ditchoom.io.datagram

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
// File-level so the [Ecn] entry constructors can reference them (an enum's entries are initialized
// before its companion object, so companion consts are off-limits in entry arguments).

/** Congestion Experienced (11) — the only in-range ECN codepoint above the ignore-listed 0/1/2. */
private const val CE_CODEPOINT = 3

/** Read-side sentinel codepoint for an unreported ECN value. */
private const val UNKNOWN_CODEPOINT = -1

/** Mask selecting the ECN field — the low 2 bits — of a TOS / Traffic-Class octet. */
private const val ECN_FIELD_MASK = 0x3

/**
 * The ECN (Explicit Congestion Notification) codepoint of a datagram — RFC 3168 / RFC 9331 (L4S).
 *
 * The two low bits of the IP TOS / Traffic Class octet. **Read-side only**: [Unknown] is the typed
 * absent state for a platform that cannot report the received codepoint (per the §7.2 degradation
 * policy). The send side speaks [EcnPreference], which has no unknown to misuse — "never a valid
 * send value" used to be documentation on this type; now it is a type distinction. On a link's send a mark of [Unknown] is
 * treated as [NotEct]; [Unknown] is not [NotEct] when read (the sender did not mark it vs the platform cannot say).
 */
@ExperimentalIoApi
enum class Ecn(
    val codepoint: Int,
) {
    /** Not ECN-Capable Transport (00). */
    NotEct(0),

    /** ECN-Capable Transport, ECT(1) (01). */
    Ect1(1),

    /** ECN-Capable Transport, ECT(0) (10). */
    Ect0(2),

    /** Congestion Experienced (11). */
    Ce(CE_CODEPOINT),

    /** The received codepoint is unavailable on this platform (read-side sentinel only). */
    Unknown(UNKNOWN_CODEPOINT),
    ;

    companion object {
        /** Map the low 2 bits of a TOS/TClass octet to an [Ecn]; [Unknown] for out-of-range input. */
        fun fromCodepoint(value: Int): Ecn {
            val field = value and ECN_FIELD_MASK
            return entries.firstOrNull { it.codepoint == field } ?: Unknown
        }
    }
}

/** The mark a sender may set that carries this codepoint: [Ecn.Ce] and [Ecn.Unknown] are not send values and send as [SendMark.NotEct]. */
@ExperimentalIoApi
@InternalIoApi
fun Ecn.toSendMark(): SendMark =
    when (this) {
        Ecn.Ect0 -> SendMark.Ect0
        Ecn.Ect1 -> SendMark.Ect1
        Ecn.NotEct, Ecn.Ce, Ecn.Unknown -> SendMark.NotEct
    }

/** The codepoint this mark sends. */
@ExperimentalIoApi
@InternalIoApi
fun SendMark.toEcn(): Ecn =
    when (this) {
        SendMark.NotEct -> Ecn.NotEct
        SendMark.Ect0 -> Ecn.Ect0
        SendMark.Ect1 -> Ecn.Ect1
    }
