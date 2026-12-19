package com.ditchoom.http.h2

import com.ditchoom.address.Dial
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent

/**
 * Runs one server byte stream against a client with one request open, delivered in the pieces [cuts] ends at (each cut
 * an exclusive end offset, the last = the stream's length), then the peer's FIN. Returns what an application saw: the
 * exchange's events, how many times it ended, the client's verdict, and whether the machine refused input. The same
 * stream must give the same answer however it is cut; nothing may stay kept once the link is over.
 */
fun replay(
    server: ByteArray,
    cuts: IntArray,
    post: Boolean,
): String {
    val rig = Rig(hello = ByteArray(0))
    val head = if (post) request(Method.Post, "/", "host" to "h") else request(Method.Get, "/", "host" to "h")
    val content = if (post) Scripted(listOf("ab", "c"), fieldsOf("x-t" to "1")) else RequestContent.None
    val (_, events) = rig.open(Dial(content, head))
    rig.h.flush()
    var at = 0
    for (end in cuts) {
        if (rig.h.isEnded || rig.h.hasRefused) break
        rig.h.feed(buffer(server.copyOfRange(at, end)))
        at = end
    }
    if (!rig.h.isEnded && !rig.h.hasRefused) rig.h.finish()
    if (!rig.h.isEnded) rig.h.advance(H2Settings.Default.closeWait.inWholeNanoseconds)
    check(events.ended == 1) { "the exchange ended ${events.ended} times: ${rig.log}" }
    rig.h.assertNothingKept()
    // Content arrives in as many pieces as the reads cut it into: compared as the whole body.
    val log = rig.log.filter { !it.startsWith("s piece ") }
    return "$log body=${events.body} verdict=${rig.client.verdict(
        com.ditchoom.outcome.End
            .Lost(com.ditchoom.outcome.LossKind.Other),
    )} refused=${rig.h.hasRefused}"
}
