---
sidebar_position: 2
title: Redirects
---

# Redirects

An HTTP client follows redirects (RFC 9110 section 15.4) by default, whatever the version. [The client](./client.md) does it for every
call.

**Was:** a 3xx answer was the answer. **Now:** it is followed, within the limits below. **To turn it off:** `Redirects.Off`, for the client
or for one request (a request's own setting wins).

```kotlin
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.send

suspend fun askOnce(http: HttpClient) {
    val request = HttpRequest.of(Method.Get, "https://example.com/old").withRedirects(Redirects.Off)
    println(http.send(request, Bodies.Text)) // the 3xx comes back as it is
}
```

## What is followed

| Answer | Next request |
|---|---|
| 301, 302 | POST becomes GET and its content and content fields are dropped; every other method is kept, with its content when it can be sent again |
| 303 | everything but GET and HEAD becomes GET and its content is dropped; GET and HEAD stay |
| 307, 308 | same method, same content (sent again) |
| 300, 304, and any other 3xx | not followed: you get the answer |

`Location` is resolved against the request's URL (RFC 3986 section 5), including `../` and `//host/path`. A fragment on the request is
carried to the next one unless `Location` has its own (RFC 9110 section 10.2.2).

## What stops a redirect, and what you get

You get the 3xx itself, as `HttpResult.Redirection.NotFollowed`. Its `why` says the reason, and its `chain` the redirects followed before it:

- `TurnedOff`: you asked for `Redirects.Off`.
- `NotAutomatic`: a 3xx that is no automatic redirect.
- `LocationRefused`: not an http or https URL, or it carries user information (`https://user:pw@host/`), or its host, port or path is not valid.
- `ToCleartext`: the redirect goes from https to http.
- `ContentNotRepeatable`: the request has content that can only be sent once (a stream) and the redirect needs it sent again (307, 308, or a method that stays).
- `LimitReached(limit)`: another redirect came after `limit` were followed (10 by default, at most 50).
- `Loop`: the redirect leads to a request already made on this call (same method and URL).
- `RetryAfterTooLong`: the server asks to wait longer than the policy allows (5 seconds by default).

304 is `Redirection.NotModified`. 300, and a redirect without a usable `Location`, is `Redirection.Other`.

If a redirect was followed and the next server cannot be reached, the call is `NoResponse`, not `NotSent`: the first server may have acted.

## Where a redirect may lead

**A server can send you to any address, private ones included:** `127.0.0.1`, `10.x.x.x`, or the address where a cloud machine reads its own
credentials. By default the client allows all of them. If your program fetches URLs that strangers give it, say which addresses it may call, on
the owner's configuration:

```kotlin given="appScope: CoroutineScope"
import com.ditchoom.http.client.httpClient

val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
val http = ConnectionScope(appScope, config).httpClient()
println(http)
```

The check sees each address just before it is dialled, for the first URL and for every redirect, so a name that points to a private address is
refused too (`NotSent` or, after a redirect, `NoResponse`, with `Unreachable(NotAllowed)`).

If you know the servers you mean to talk to, be stricter: turn the following off and check each URL, the first one too, against their names:

```kotlin
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.http.UrlParse
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.send

private val trusted = setOf("images.example.com", "cdn.example.com")

private fun isTrusted(url: Url): Boolean = url is Url.Https && url.origin.host.toString() in trusted

/** The text at [first], or nothing when it leads anywhere but to a trusted server. */
suspend fun fetchTrusted(http: HttpClient, first: Url): String {
    var url = first
    repeat(5) {
        if (!isTrusted(url)) return ""
        val request = HttpRequest.of(Method.Get, url).withRedirects(Redirects.Off)
        val answer = http.send(request, Bodies.Text)
        if (answer is HttpResult.Success) return answer.value
        if (answer !is HttpResult.Redirection.NotFollowed) return ""
        val next = Url.parse(answer.location)
        if (next !is UrlParse.Parsed) return ""
        url = next.url
    }
    return ""
}
```

This is a list of servers you know. A list of names to avoid would not do: a stranger can point a name of theirs at a private address after you
looked. That is what the dial check above is for.

## What goes along

- **To the same origin** (scheme, host and port): the method, the URL, and every field you set.
- **To another origin**: the method, the URL, and of your fields only `Accept`, `Accept-Encoding`, `Accept-Language`, `User-Agent`, and
  what describes content that is sent again (`Content-Type`, `Content-Language`, `Content-Encoding`, `Content-Length`). Every other field stays behind,
  `Authorization` and `Cookie` as well as your own `X-Api-Key`, because the client cannot know which one is a secret. It does not come back
  if a later redirect returns to the first origin.
- When the content is dropped, so is what described it (`Content-Type`, `Digest`, `Last-Modified`, `Expect` and the like).
- Fields the client generates itself (`Host`, the connection's own) are the next connection's.

If another origin needs one of your fields, name it. The server that answers the redirect chooses where the field goes, so name a credential
only when every server you call may see it:

```kotlin
import com.ditchoom.http.Redirects
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.sansio.FieldName

fun traced(follow: Redirects.Follow): HttpSettings =
    HttpSettings.Default.withRedirects(follow.withFieldsAcrossOrigins(listOf(FieldName("X-Trace-Id"))))
```

The observer is told which fields stayed behind, by name and never by value: `RedirectFieldsWithheld`, in the layer `HttpClients`.

## The way it went

A block that reads the answer has `chain`: `RedirectChain.None` when the first answer was the answer, `Followed(hops)` when redirects led to
it. Each hop has the status, the URL it left and the URL it went to; the final address is `chain.hops.last().to`.

## Time and cleanup

- A timeout you put around the call covers the whole chain; the client's own waits (a free connection, a free stream, a read) apply to each hop.
- A redirect's own content is read and dropped, up to 16 KiB, so the connection can serve the next request; a longer one resets the stream
  (HTTP/2, HTTP/3) or closes the connection (HTTP/1.1).
- `Retry-After: 3` on a redirect is waited for, up to the policy's limit. **A `Retry-After` with a date is not waited for:** the client has no
  calendar, so with `Retry-After: Wed, 21 Oct 2026 07:28:00 GMT` it follows at once. If you need that wait, turn the following off
  (`Redirects.Off`) and read the field from the answer: `answer.head.fields`.
