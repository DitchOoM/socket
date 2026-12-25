---
sidebar_position: 3
title: URLs
---

# URLs

`Url.parse`, `Origin.parse`, a redirect's `Location` and the server's request target all read one thing: an absolute `http` or `https`
URL in the syntax of RFC 3986, and nothing a browser would guess at. A text we read is the text a peer reads, or we refuse it with a
typed `UrlProblem`. We do not follow the WHATWG URL Standard's repairs. Where the two differ, the table says which way we go and why.

| A browser (URL Standard) | Us | Why |
|---|---|---|
| strips tabs, newlines, and spaces or controls around the text | refused | one text must not name two places |
| reads a backslash as a slash | refused | RFC 3986 has no such delimiter |
| reads `http:host`, `http:/host`, `http:////host` | refused (`NoScheme`, `NoAuthority`) | the scheme is followed by `//` and one authority |
| accepts user information (`user:pw@host`) | refused (`UserInfo`) | RFC 9110 section 4.2.4: the host must never be in doubt |
| percent-decodes a host | refused | a host is not percent-decoded |
| reads `http://host:/` (a colon, no port) as the scheme's port | the same: an empty port is no port (RFC 3986 section 3.2.3), and the authority handed up has none | one reading |
| accepts port 0 | refused (`BadPort`) | 0 is not a port to connect to |
| reads `127.1`, `0x7f.1`, `0x7f000001`, `foo.0x4`, `2130706433` as IPv4 | refused (`BadHost`, `NumericLastLabel`) | an IPv4 address is four decimal octets: a last label that is a number in any form is an address or the host is refused, never a name |
| reads `010.0.0.1` as `8.0.0.1`, also in `[::ffff:010.0.0.1]` | refused | RFC 3986 dec-octet has no leading zero |
| accepts a zone in an IPv6 host (`[fe80::1%25eth0]`) | refused (`ZoneInText`) | RFC 6874 is not offered; an application gives a zone typed, as `Host.Literal` of an address parsed with it |
| encodes spaces, quotes, `<`, `>`, `{`, `}`, `\`, `^`, a backquote and non-ASCII octets in a path or query | refused (`BadTarget`) | the target is RFC 3986 octets as written: encode it with `RequestDraft` |
| removes `.` and `..` segments, lower-cases percent escapes | kept as written | the target goes on the wire as the text says; a server normalises |
| keeps one trailing dot in a host, also in the Host field | kept in the host: `example.com.` is another `Host.Name` than `example.com`, a resolver is asked with the dot, and connections are not shared between the two. The Host field, the certificate name and the SNI are the name without it. Two or more dots are refused (`TrailingDots`) | the dot says that the name is absolute (RFC 1034 section 3.1), which only a resolver uses; browsers and OkHttp send it in the Host field too, and many servers do not know the name with it |
| does not enforce DNS lengths | label over 63 or name over 253 octets refused | RFC 1035 |
| maps and checks a non-ASCII host with UTS #46 | lower-cased and punycoded as written; a label that is ASCII once it is lower-cased (U+212A, the Kelvin sign) is refused | no mapping tables are shipped |

The same rules read a host wherever it is read: `Host.parse`, a URL, an origin, a `Location`, the Host field, the target of a CONNECT or in the
absolute form, and `:authority` of HTTP/2 and HTTP/3. The port is 1 to 65535, or none (`host:` is `host`; a CONNECT needs one) there too. A server refuses a request whose host is none by
these rules (400, or the stream error of a malformed message), and a client does not send one.

## Which host a request is for

A request can name its host in two places. A server reads both once and hands your handler one answer, `request.authority`, a
`RequestAuthority`: `Named` with an `Authority`, or `Unnamed` for a request that names none.

| Version | The authority | Refused |
|---|---|---|
| HTTP/1.1 | the target's, when it is a URL or a CONNECT's, whatever Host says (RFC 9112 section 3.2.2); else Host | a second Host, or none |
| HTTP/2, HTTP/3 | `:authority`; else Host (RFC 9113 section 8.3.1, RFC 9114 section 4.3.1) | a second Host, or a Host that names another host or port than `:authority` |

A proxy that rewrites `:authority` and keeps the original Host sends such a request: a server of this library refuses it.

The scheme of a request does not say whether the connection is TLS: the connection does. An `http` request can arrive over TLS and an `https` one without (a proxy
that terminates it), and the default port an authority without one stands for is the request's own scheme's, as it was sent.

Make routes, checks and cache keys of `request.authority`. The Host field stays among the fields; over HTTP/2 it holds `:authority` when the request
had one.

A `Location` is resolved by RFC 3986 section 5 and then read the same way; a value with a byte outside printable ASCII is refused.
