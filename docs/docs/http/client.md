---
sidebar_position: 1
title: The HTTP client
---

# The HTTP client

One client for every server and for HTTP/1.1 and HTTP/2. You make it once, keep it, and call it with a URL.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.Unsuccessful
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.transport.connectionScope

suspend fun showGreeting() =
    connectionScope {
        val http = httpClient()
        when (val answer = http.get("https://api.example.com/greeting", Bodies.Text)) {
            is HttpResult.Success -> println(answer.value)
            is HttpResult.ClientError.NotFound -> println("no greeting today")
            is Unsuccessful -> println("failed: $answer")
        }
    }
```

An app keeps one owner for its lifetime, `val net = ConnectionScope(appScope)`, and one client, `val http = net.httpClient()`. When the
owner ends, the client ends with it.

## What a call answers

A call never throws because of the network. It answers an `HttpResult`:

| Result | Means |
|---|---|
| `Success` | a 2xx, with the value you asked for |
| `ClientError.…`, `ServerError.…` | the server's 4xx or 5xx, one case for each registered status, with the head and the start of the content |
| `Redirection.…` | a redirect that was not followed; see [Redirects](./redirects.md) |
| `Unreadable` | a 2xx whose content is not what your decoder reads |
| `Incomplete` | a 2xx whose content was cut: the head and how many bytes came |
| `NotSent` | the server certainly did not act on it: sending it again is safe |
| `NoResponse` | the server may have acted on it: only you know whether to send it again |

There is no time limit unless you set one: put `withTimeout` around the call. Cancelling a call ends only that call.

## JSON, chosen once

Add the `http-json` module and choose the codec on the client. A call then names only the type.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.json.JsonCodec
import com.ditchoom.http.json.get
import com.ditchoom.http.json.post
import kotlinx.serialization.json.Json

suspend fun users(http: HttpClient) {
    val api = http.withCodec(JsonCodec(Json))
    val names: HttpResult<List<String>> = api.get("https://api.example.com/names")
    val made: HttpResult<String> = api.post<String, String>("https://api.example.com/names", "Ada")
    println("$names $made")
}
```

A type without a serializer is `NotSent(NoCodecFor)`, and a text that is no URL is `NotSent(BadUrl)`: nothing goes out for either.

## Big answers

Read a big answer as it arrives, in a block. The block runs for a 2xx only. It reads the connection's own memory, so nothing is copied, and a
slow reader slows the server down instead of filling memory. What the block returns is the call's value.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get
import com.ditchoom.io.readEach

suspend fun countBytes(http: HttpClient): HttpResult<Long> =
    http.get("https://files.example.com/video") {
        var bytes = 0L
        body.readEach {
            bytes += remaining
            skip()
        }
        bytes
    }
```

If the block returns early, the rest is not waited for. HTTP/2 ends that one stream. HTTP/1.1 closes that connection, unless the server declared the length and at most 16 KiB are still to come: those are dropped as they arrive, and the connection is used again. If they have not all arrived after a second, it is closed too.

## Uploads with progress

`HttpContent.of` sends a value; `HttpContent.streamed` writes while the call runs. If the server says no part way, your next write fails and
the call answers the server's status.

```kotlin
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Method
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.send
import com.ditchoom.io.write
import com.ditchoom.sansio.TransferTotal

suspend fun upload(http: HttpClient) {
    val content =
        HttpContent.streamed("text/plain", TransferTotal.Known(10.bytes)) {
            write { writeText("first") }
            write { writeText("later") }
        }
    val request = HttpRequest.of(Method.Put, "https://files.example.com/notes").withContent(content)
    val track = CallTracking.Default.onUpload { p -> println("${p.sent} sent") }
    println(http.send(request, Bodies.Discard, track))
}
```

## One server with its own credentials

`at` gives you one origin of the client. What you add there goes to that origin only: a redirect to another server drops it.

```kotlin
import com.ditchoom.http.FieldNames
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get

suspend fun account(http: HttpClient, token: String) {
    val bank = http.at(Origin.Https("bank.example.com")).step { fields, _ -> fields.add(FieldNames.Authorization, "Bearer $token") }
    println(bank.get(RequestTarget("/account"), Bodies.Text))
}
```

## Connections

- Over TLS the server picks HTTP/2 or HTTP/1.1 while the connection is set up. Without TLS it is HTTP/1.1, unless you ask for
  `Versions.Only(HttpVersion.Http2)`.
- HTTP/2 uses one connection for each server, HTTP/1.1 up to six. An unused one is closed after 55 seconds. `HttpSettings.withPool` changes that.
- `http.shutdown()` lets the calls under way finish. Its report names each request that got no answer.

## When a request is sent again

The client sends a request again by itself, once, on another connection:

- when the server certainly did not act on it: it refused the request before it read it, answered 421 (the wrong connection for this server),
  or asked for HTTP/1.1 instead of HTTP/2. This holds for every method.
- when a `GET`, `HEAD` or `OPTIONS` without content went out on a connection that had answered before, and that connection ended without a
  single byte of this answer. A server that closes an unused connection at that moment looks just like this. The server may still have read
  the request, so a `GET` that changes something could run twice. `HttpSettings.Default.withResend(Resend.Never)` turns this case off. The
  observer is told each time (`RequestResent`).

Content that you write while the call runs (`HttpContent.streamed`) is never sent twice. Everything else is yours to decide: `NotSent` means
the server did not act and you may ask again; `NoResponse` means it may have.

## Limits

| What | Default | Change it with |
|---|---|---|
| Content a decoder reads (`Bodies.Text`, JSON) | 8 MiB; more is `NoResponse(ContentTooLarge)`, and the client stops reading there | `HttpSettings.withMaxContentBytes`, or a block, which has no limit |
| Content kept of an error answer | 64 KiB; `content.originalSize` says how much there was, or `AtLeast` when it was not all read | `HttpSettings.withEvidence` |
| Head of an answer | 64 KiB and 256 fields | `withH1`, `withH2`, each with its `HeadLimits` |
| Interim heads (1xx) before an answer | 100; more is `NoResponse(TooManyInterimHeads)` | fixed |
| Wait for a free connection | no limit | `HttpSettings.withPool(PoolLimits.Default.withWait(...))`; past it the call is `NotSent(Busy)` |

The client neither asks for compressed answers nor unpacks them. If you add an `Accept-Encoding` field yourself, you get the bytes as the
server packed them.
