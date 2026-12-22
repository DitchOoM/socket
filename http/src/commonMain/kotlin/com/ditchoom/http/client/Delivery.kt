package com.ditchoom.http.client

/** Where the content of a call's 2xx goes. Any other answer's is always kept whole, within the client's bound. */
internal sealed interface Delivery {
    /** Kept until it is whole, then decoded; also what has begun of a response whose content goes nowhere yet. */
    object Decoded : Delivery

    /** Lent to the caller's block, through [content]. */
    class ToBlock(
        val content: LentContent,
    ) : Delivery
}
