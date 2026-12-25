@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpWatch
import com.ditchoom.http.tell
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where

// Tells the observer how a request began and how it was answered: the facts that need a request's own fields. Each is built
// only when the connection is watched.

/** The request on [stream], whose [section] [role] received, was started. Its text is made only when the connection is watched. */
internal fun HttpWatch.requestStarted(
    role: H3Role,
    stream: H3Stream,
    section: ReceivedSection,
) = requestStarted(role, stream, section.pseudo, section.fields)

/**
 * [requestStarted] of a request whose pseudo-header fields are [head] and the rest [rest], as the connection holds them. The text of
 * a field is made only when the connection is watched.
 */
internal fun HttpWatch.requestStarted(
    role: H3Role,
    stream: H3Stream,
    head: List<QpackHeaderField>,
    rest: Fields,
) = tell { link ->
    val fields = if (rest.size == 0) head else head + rest.toQpack()
    var method = ""
    var authority = ""
    var target = ""
    val plain = ArrayList<Pair<String, String>>(fields.size)
    for (field in fields) {
        when (field.name) {
            ":method" -> method = field.value
            ":authority" -> authority = field.value
            ":path" -> target = field.value
            // The host of a request that names it in Host alone (RFC 9114 section 4.3.1), beside the field itself.
            "host" -> {
                if (authority.isEmpty()) authority = field.value
                plain.add(field.name to field.value)
            }
            else -> if (!field.name.startsWith(":")) plain.add(field.name to field.value)
        }
    }
    val cut = target.indexOf('?')
    val path = if (cut < 0) target else target.substring(0, cut)
    val query = if (cut < 0) "" else target.substring(cut + 1)
    RequestStarted(
        Where.Stream(link, stream.streamId.id),
        role,
        target(Shown(verbOf(method)), Shown(authority), Shown(path), query),
        headers(plain),
    )
}

/** The request on [stream] was answered with [status]. */
internal fun HttpWatch.requestAnswered(
    role: H3Role,
    stream: H3Stream,
    status: Int,
) = tell { link -> RequestAnswered(Where.Stream(link, stream.streamId.id), role, status) }

// A method is a token the peer chose: the standard ones are named, any other is not copied into a fact.
private fun verbOf(method: String): String =
    when (method) {
        "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH" -> method
        else -> "OTHER"
    }
