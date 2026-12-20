package com.ditchoom.tcp

/**
 * Where bytes written to a TCP or TLS connection stand, in the words every protocol shares (see `Delivery`). TCP has no per-message
 * completion and no peer refusal, so there is no `Completed` and no `Refused`. [Acked] is only visible where the kernel
 * says its send queue drained (Linux native, Apple); on JVM, Android and Node the bytes end [Sent].
 *
 * ```
 * when (d) {
 *     is TcpDelivery.Pending -> wait()
 *     is TcpDelivery.Delivered -> done()
 *     is TcpDelivery.Undelivered -> if (d is TcpDelivery.NotSent) resend()
 * }
 * ```
 */
sealed interface TcpDelivery {
    /** Still on its way: [Queued] or [Sent]. */
    sealed interface Pending : TcpDelivery

    /** The peer's TCP has it: [Acked]. */
    sealed interface Delivered : TcpDelivery

    /** It did not arrive or is not known to have: [NotSent] or [SentNoAck]. */
    sealed interface Undelivered : TcpDelivery

    /** In our send queue. */
    data object Queued : Pending

    /** The system took it. */
    data object Sent : Pending

    /** The kernel's send queue drained. */
    data object Acked : Delivered

    /** No byte left our library. */
    data object NotSent : Undelivered

    /** Some or all of it left; it may have arrived. */
    data object SentNoAck : Undelivered
}
