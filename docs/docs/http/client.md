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

The HTTP modules are experimental until their 1.0: opt in once, in your build.

```kotlin skip="a build script"
kotlin {
    compilerOptions {
        optIn.add("com.ditchoom.http.ExperimentalHttpApi")
        optIn.add("com.ditchoom.sansio.ExperimentalSansIoApi") // progress, interceptors, steps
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
| `Unreadable` | the server answered, and your decoder cannot have the content: it is not what the decoder reads (`Undecodable.WrongFormat`), it came compressed and does not unpack (`Undecodable.Corrupt`; another try can help), or more than the client holds for one (`ResponseTooLarge`); with the head and the start of the content |
| `Incomplete` | a 2xx whose content was cut: the head and how many bytes came |
| `NotSent` | the server certainly did not act on it: sending it again is safe |
| `NoResponse` | the server may have acted on it: only you know whether to send it again |

**Safe to send again and useful to send again are two things.** A text that is no URL is `NotSent`, and stays so however often you send it.
Every result that is no success has a `kind`, one of eleven for the whole library: what to do, and what to say (see
[Error handling](../core-concepts/error-handling.md)). `kind.retry` says whether asking again can help: `NotAsIs` when the same call fails the same way.
**The kind never says that sending twice is safe; `NotSent` does.** For a payment read [the payment example](../core-concepts/error-handling.md#the-payment-ask-the-result-first) first.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry

suspend fun greetingWithOneMoreTry(http: HttpClient): HttpResult<String> {
    val url = "https://api.example.com/greeting"
    val first = http.get(url, Bodies.Text)
    if (first !is HttpResult.NotSent || first.kind.retry == Retry.NotAsIs) return first
    delay(1.seconds)
    return http.get(url, Bodies.Text)
}
```

What a status means, as a kind:

| Status | `kind` |
|---|---|
| 401 | `Declined.LoginNeeded` |
| 407, 511 | `NeedsUser(SignInToNetwork)`: the proxy's or the network's login, not your service's |
| 408, 504 | `TooSlow` |
| 423, 425, 429, 503, and 413 with a `Retry-After` | `Busy(wait)`: `Wait.AtLeast(time)` from `Retry-After`, `Wait.Unstated` without one |
| 502 | `NoConnection`: the gateway has no connection to the server behind it |
| 507 | `NeedsUser(FreeSpace)`: the server is full, so make room there and ask again (`ServerError.InsufficientStorage`) |
| 501, 505, 510 | `Declined`: it cannot, or will not, do this |
| 500 and every other 5xx | `PeerBroken` |
| 404 and every other 4xx, and a redirect that was not followed | `Declined` |

**Time.** A call on which nothing moves for 10 seconds ends as `Silent`: the server sent no byte of its answer, and the network took none of
your request. It is not a limit for the whole call: an upload or a download may take any time while it moves, however large the buffer it was
handed over in (at least 64 KiB must go within the limit). Change it with `HttpSettings.withSilence(Silence.After.of(…))`, or for one request
with `HttpRequest.withSilence(…)`; `Silence.Off` switches it off. For a limit on the whole call put `withTimeout` around it: it throws
`TimeoutCancellationException`, and does not say whether the request had left. Connecting has its own limit, of the owner's configuration
(`TransportConfig.withConnectTimeout`), and so has the wait for a turn: the clock starts when the request has its connection and, on HTTP/2 and HTTP/3,
its stream. Cancelling a call ends only that call.

Only the server's time counts: while your block does something other than read, or your upload has not given its next piece, no clock runs. A
call that waits for a free connection (six to one server on HTTP/1.1), or for a server that allows no more requests at once (HTTP/2, HTTP/3), has not begun: it waits
until it is its turn, also when that takes longer than the silence limit. The one exception is a server that allows no request at all although none runs: nobody but the server
can end that wait, so after the limit the call is `NotSent(Busy(HttpBusy.Streams))`. [`onState`](./transfer-progress.md#what-a-call-is-doing) shows such a call as `Queued`.

An answer of any size can be kept whole with `body.retainAll(limit)`, or piece by piece with `retain()`: what you keep is yours, bounded by the limit
you give, and the connection reads on.

On HTTP/2 and HTTP/3 an answer you hold without reading it stops only its own call: the other calls of the connection go on, and
their clocks run as always. Two things can still stop all calls of a connection until you read on. On HTTP/3, answers you read fast at first and
then held: each may bring up to 64 MiB, and all of a connection 128 MiB. On HTTP/2, a `heldBytes` of your own that is less than the windows
need. No clock runs for the other calls meanwhile. Then it goes on from where it stood: a call ends once the server had room for the whole limit, in one go or in parts, and said nothing to it. If you keep bodies open for long,
bound that wait with `PoolLimits.withWait` (see [Limits](#limits)) or put `withTimeout` around the call.

**Exceptions** come from your side only: what your block or your upload throws, a cancelled caller, and a request built wrongly
(`HttpRequest.withField` with a line end in the value).

## Reading a field of the answer

```kotlin
import com.ditchoom.http.FieldNames
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.head
import com.ditchoom.http.textOr

suspend fun versionOf(http: HttpClient, url: String): HttpResult<String> = http.head(url) { head.fields.textOr(FieldNames.ETag, "no version") }
```

An error answer has its head too: `failed.head.fields.textOr(...)`. A few have a name of their own: `retryAfter`, and `challenges` of
`Unauthorized`.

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

The short verbs find a missing serializer when the call is made; the compiler does not see it. Name the serializer and the compiler does: this
does not compile for a class that is not `@Serializable`.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get
import com.ditchoom.http.json.JsonBody
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
class Person(val name: String)

suspend fun person(http: HttpClient): HttpResult<Person> =
    http.get("https://api.example.com/people/1", JsonBody.decoder(Json, Person.serializer()))
```

An interface whose calls are [generated](./generated-apis.md) finds it when you build.

## Big answers

Read a big answer as it arrives, in a block. The block runs for a 2xx only. It reads the connection's own memory, so nothing is copied, and a
slow reader slows the server down instead of filling memory (see the [limits](#limits)). What the block returns is the call's value.
The answer is the block's only while it runs: used later, every part of it throws `ResponseAfterBlock`. `head.toHead(BufferFactory.managed())`
makes a copy to keep.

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

The [short JSON verbs](#json-chosen-once) work there too: `bank.withCodec(JsonCodec(Json)).get<Account>(RequestTarget("/account"))`.

### A token that runs out

A step is asked for every attempt of a call. So an interceptor that gets a new token and runs the attempt again sends the new one. Here one
refresh serves all the calls that found the same token old.

```kotlin
import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Status
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/** [login] answers a new token. */
class Tokens(private val login: suspend () -> String) : Interceptor {
    private val refreshing = Mutex()

    @Volatile
    var current: String = ""
        private set

    override suspend fun <R> intercept(call: CallInfo, attempt: Attempt<R>): CallResult<R> {
        val used = current
        val first = attempt.run()
        val why = (first as? CallResult.Failed)?.failure
        if ((why as? AnsweredNo)?.status != Status.Unauthorized) return first
        refreshing.withLock { if (current == used) current = login() }
        return attempt.run() // once: a second 401 is the answer
    }
}

fun bank(http: HttpClient, tokens: Tokens): HttpOrigin =
    http
        .at(Origin.Https("bank.example.com"))
        .step { fields, _ -> fields.add(FieldNames.Authorization, "Bearer ${tokens.current}") }
        .intercept(tokens)
```

Log in on the client itself, not on `bank`: that call has no token and no interceptor. A value that cannot be a field, such as a token read
with its line end, is not sent and not thrown: the call is `NotSent(FieldNotAllowed)`.

## Connections

- Over TLS the server picks HTTP/2 or HTTP/1.1 while the connection is set up. Without TLS it is HTTP/1.1, unless you ask for
  `Versions.Only(HttpVersion.Http2)`.
- HTTP/2 uses one connection for each server, HTTP/1.1 up to six. An unused one is closed after 55 seconds. `HttpSettings.withPool` changes that.
- `http.shutdown()` lets the calls under way finish. Its report names each request that got no answer.
- A thread you gave the client (`HttpSettings.withDispatcher`) is closed after `shutdown()` returned, never before: what still waits on a closed
  thread may never go on. The same holds for every dispatcher, HTTP/2 option or scope you hand to a connection: first the connection, then its thread.

## When a request is sent again

The client sends a request again by itself, once, on another connection:

- when the server certainly did not act on it: it refused the request before it read it, answered 421 (the wrong connection for this server),
  or asked for HTTP/1.1 instead of HTTP/2. This holds for every method.
- when a `GET`, `HEAD` or `OPTIONS` without content went out on a connection that had answered before, and that connection ended without a
  single byte of this answer. A server that closes an unused connection at that moment looks just like this. The server may still have read
  the request, so a `GET` that changes something could run twice. `HttpSettings.Default.withResend(Resend.Never)` turns this case off. The
  observer is told each time (`RequestResent`).

Content that you write while the call runs (`HttpContent.streamed`) is never sent twice. Everything else is yours to decide: `NotSent` means
the server did not act and asking again is safe; `NoResponse` means it may have. `retry` of both says whether it can help.

## Compressed answers

The client asks for gzip and gives you the content unpacked, over every HTTP version. You notice it in three places:

- `head.fields` of an answer that came packed has no `Content-Encoding` and no `Content-Length`: they describe the packed bytes.
- `HttpSettings.maxContentBytes`, `HttpResult.Incomplete.received` and everything you read count unpacked bytes. `download` and the progress of a
  transfer count what came over the network.
- A packed content that is damaged, cut or followed by other bytes is never a success: `Unreadable` with `Undecodable.Corrupt` when it is read whole, and for
  a block a `body` that ends with `End.Lost(MessageBoundary)`. With `Bodies.Discard` nothing is unpacked, so damage is not noticed there, and the limit counts the packed bytes.

To handle it yourself, say `Accept-Encoding` in the request (`identity` for no compression): you get the head and the bytes as the server sent them.
A request with a `Range` does not ask for compression, and an encoding the client did not ask for is left as it is.

## Limits

| What | Default | Change it with |
|---|---|---|
| Content a decoder reads (`Bodies.Text`, JSON) | 8 MiB; more is `Unreadable(ResponseTooLarge)`, and the client stops reading there | `HttpSettings.withMaxContentBytes`, or a block, which has no limit |
| Memory held for a block that does not read, HTTP/1.1 | 1 MiB for each connection, up to six to one server; then the server waits | `HttpSettings.withHeldBytes` |
| The same, HTTP/2 | 1 MiB for each call, 101 MiB for each connection: `maxConcurrentStreams` (100) times `streamWindow` (1 MiB), and up to 1 MiB of answers that are whole. With the read buffers they lie in it is at most 130 MiB. The product follows your settings: a window of 8 MiB makes it 800 MiB, unless you allow fewer streams. An answer in parts of less than 1 KiB on average takes more, as each part is an object, of which there are at most 130,000: before that, small parts nobody reads are joined, one copy of each. A whole answer you do not read keeps a call's place for each full MiB of it | `H2Settings.withStreamWindow`, `withMaxConcurrentStreams`; a `TransportConfig.withHeldBytes` below its default of 64 MiB bounds the connection too, and once held answers fill it, all its calls wait until you read |
| The same, HTTP/3 | 1 MiB for each call and 100 MiB for each connection at first. QUIC gives more to those that read fast enough to need it, up to 64 MiB and 128 MiB, and a block that stops reading then holds that much | `QuicClientOptions.withFlowControl`: `withInitialMaxStreamDataBidiLocal`, `withInitialMaxData` at first, `withMaxStreamWindow`, `withMaxConnectionWindow` at the most |
| Unpacked ahead of blocks that read a compressed answer | in addition to the packed bytes above: 32 KiB for each call, and 8 MiB for all calls of the client together, of which one call takes at most 1 MiB. Past that the next bytes stay packed until the block has read | `HttpSettings.withHeldBytes` for less than 1 MiB a call; the rest is fixed |
| Compressed bytes in a row that unpack to nothing, read by a block | 1 MiB; more ends its `body` with `End.Overrun(HeldBytes, 1 MiB)`. `withHeldBytes` does not change it | fixed |
| Work between two points of cancellation, unpacking | 64 KiB of packed bytes that become less, or 4 MiB of unpacked bytes: then others get a turn and a cancel or a timeout is seen | fixed |
| Content kept of an error answer | 64 KiB; `content.originalSize` says how much there was, or `AtLeast` when it was not all read | `HttpSettings.withEvidence` |
| Head of an answer | 64 KiB and 256 fields | `withH1`, `withH2`, each with its `HeadLimits` |
| Interim heads (1xx) before an answer | 100; more is `NoResponse(TooManyInterimHeads)` | fixed |
| Wait for a free connection | no limit | `HttpSettings.withPool(PoolLimits.Default.withWait(...))`; past it the call is `NotSent(Busy)` |

## What the client does not do by itself

- **Cookies.** It keeps none. `Set-Cookie` is a field of the answer like any other, and `Cookie` is one you add with a step, for one server.
- **Caching.** It keeps no answer. A `304` is `Redirection.NotModified`: the copy you have is good.
- **Which addresses it may call.** Any, unless you say so. See [Where a redirect may lead](./redirects.md#where-a-redirect-may-lead).

It says `User-Agent: ditchoom-http`, with no version and nothing of the device, because some servers refuse a request that says nothing.
`HttpSettings.Default.withUserAgent(UserAgent.Text("Shop/3.1"))` says your app's name, `UserAgent.None` nothing. A request or a step that sets
the field itself wins.

## In a test

The `http-testkit` module has a server that lives in the test: no socket, and the test's own clock.

```kotlin
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.testkit.CannedAnswer
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.http.testkit.serveHttp
import com.ditchoom.testkit.net.FakeNetwork

class OrdersTest {
    @Test
    fun aSlowShopAnswersAndAGoneOrderIsNotFound() =
        runTest {
            val net = FakeNetwork(this)
            val shop =
                net.serveHttp(Origin.Https("api.shop.example")) { request ->
                    if (request.path == "/orders") CannedAnswer.text("[]").after(3.seconds) else CannedAnswer.of(Status.NotFound)
                }
            val http = net.httpClient(ConnectionScope(backgroundScope, net.config()))
            assertIs<HttpResult.Success<String>>(http.get("https://api.shop.example/orders", Bodies.Text))
            assertIs<HttpResult.ClientError.NotFound>(http.get("https://api.shop.example/orders/7", Bodies.Text))
            assertEquals(listOf("GET /orders", "GET /orders/7"), shop.requests.map { it.line() })
        }
}
```

`CannedAnswer.HangsUp`, `CannedAnswer.Silence` and `cutAfterHead()` make the bad days. Where your code takes a function or an interface instead
of the client, build the results yourself: `HttpResult.success(value)`, `HttpResult.ClientError.NotFound()`, `HttpResult.notSent(why)`. A status
that has no name of its own is made from its head: `HttpResult.of(head, content) { value }` answers the case that belongs to it.
