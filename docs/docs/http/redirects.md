---
sidebar_position: 3
title: Redirects
---

# Redirects

:::caution Not released
The rules and the follower are built and tested; no public client takes `Redirects` yet (the entry point is the owner's decision) and HTTP/1.1 is not connected. Do not publish this page before both are done.
:::

An HTTP client follows redirects (RFC 9110 section 15.4) by default, over HTTP/1.1, HTTP/2 and HTTP/3 alike. The rules live once, in
`:http-core`, and each version only says how to send a request and how to read and drop a response.

**Was:** a 3xx answer was the answer. **Now:** it is followed, within the limits below. **To turn it off:** `Redirects.Off`, for the client
or for one request (a request's own setting wins).

```kotlin skip="the entry point that takes a Redirects is still being decided"
val reply = client.send(request, Redirects.Off) // the 3xx comes back as it is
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

You get the 3xx answer itself, and `reply.chain` is a `RedirectChain.Stopped` that says why (`NotFollowed`):

- `TurnedOff`: you asked for `Redirects.Off`.
- `NotAutomatic`: 300, 304 or an unknown 3xx.
- `NoUsableLocation`: no `Location`, or two of them.
- `LocationRefused`: not an http or https URL, or it carries user information (`https://user:pw@host/`), or its host, port or path is not valid.
- `ToCleartext`: the redirect goes from https to http.
- `ContentNotRepeatable`: the request has content that can only be sent once (a stream) and the redirect needs it sent again (307, 308, or a method that stays).

## What fails

- `TooManyRedirects(limit, chain, next)`: another redirect came after `limit` (10 by default, at most 50) were followed. `chain` holds the
  hops followed, `next` the one that was not.
- `RedirectLoop(chain)`: a redirect led to a request already made on this call (same method and URL).

## What goes along

- The method, the URL, and every field you set, except: `Host` (the new origin's own), the content fields when the content is dropped
  (`Content-Type`, `Content-Length`, `Content-Encoding`, `Content-Language`, `Content-Location`, `Transfer-Encoding`, `Digest`,
  `Content-Digest`, `Last-Modified`, `Trailer`, `Expect`), and, when the next URL is another origin (scheme, host or port differs),
  `Authorization`, `Cookie`, `Cookie2` and `Proxy-Authorization`.
- A redirect never goes back to sending credentials: once dropped for an origin they are not in the request any more.
- Fields the client generates itself (`Host`, the connection's own) are the next connection's.

## The way it went

Every reply has `chain`: `RedirectChain.None` when the first answer was the answer, `Followed(hops)` when redirects led to it, `Stopped`
when it is a redirect that was not followed. Each `Redirected` has the status, the URL it left, the URL it went to, and the fragment. The
final address is `chain.hops.last().to`.

## Time and cleanup

- A timeout you put around the call covers the whole chain; the client's own waits (a free connection, a free stream, a read) apply to each hop.
- A redirect's own content is read and dropped, up to 16 KiB, so the connection can serve the next request; a longer one resets the stream
  (HTTP/2, HTTP/3) or closes the connection (HTTP/1.1).
- Every response of the chain is released exactly once: followed, answered, failed or cancelled. Close the reply you get.
