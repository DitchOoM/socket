---
title: Connecting to addresses strangers give you
---

# Connecting to addresses strangers give you

A link preview, a webhook or a client that follows redirects connects to where somebody else says. Without a check, that somebody can
point it at `http://169.254.169.254/`, at a database on your private network, or at a name that resolves to either (server-side request
forgery). A dial check decides about the address that is really dialled, right before the dial:

```kotlin
val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
connectTcp(Dial("169.254.169.254", 80), config) { }.fold(
    { println("connected") },
    { why -> println(why) }, // Unreachable(TransportFailure.Connect.NotAllowed), with DialRefusal.NotPublic(LinkLocal)
)
```

- **Every address is asked about, IP literals included**, on every attempt of every connect, for TCP, QUIC and `connectUdp`. A name that
  resolves to something else a moment later is judged again, by its new address.
- **Only allowed addresses are dialled.** `Connect.NotAllowed` is the answer when none was; when some were, it is what dialling those
  came to. An observer sees each refused address as an attempt either way.
- **A check that throws refuses.** One that is slow is bounded by `connectTimeout`, and nothing is dialled after it.
- **A check belongs to the config.** An HTTP client keeps its connections to itself, so one never uses a connection another config dialled.

## Your own check

```kotlin
val office = setOf(IpAddress("192.0.2.10"), IpAddress("192.0.2.11"))
val officeOnly =
    DialCheck { to ->
        if (to.ip.untranslated() in office) DialAnswer.Allow else DialAnswer.Refuse(DialRefusal.Stated("not an office address"))
    }
val config = TransportConfig.Default.withDialCheck(officeOnly)
```

Compare `untranslated()`, not the address: `::ffff:192.0.2.10`, `64:ff9b::c000:20a` and `2002:c000:20a::` all reach `192.0.2.10`.
`IpAddress.kind` says what an address is for (`IpKind.Private`, `IpKind.LinkLocal`, ...) by the IANA special-purpose registries.

## What it does not see

| Where | What happens |
|---|---|
| A proxy | The check is asked about the address given to `connectTcp`. A proxy your app talks to is that address; where the proxy connects is the proxy's to decide. |
| Apple, TCP | With a check the library resolves the name itself and dials the address, instead of leaving both to Network.framework. TLS still sends and verifies the name. A system proxy or VPN that is chosen by domain name does not see the name and is bypassed. Without a check nothing changes. |
| A NAT64 with a prefix of its own | An IPv6 address can stand for a private IPv4 one. Android and Apple devices ask the network for its prefix (RFC 7050) and check the IPv4 address too; if the network does not answer, the address is refused. On the JVM, Linux and Node the prefix is not looked for: only the well-known `64:ff9b::/96` is recognised. |
| `Quiche.connectOver` | It takes a socket and an address of yours and no config, so no check is asked. |
| WebTransport in a browser | The browser does not say which address it dials. A connect with a check is refused (`WebTransportFailure.DialCheckNotPossible`), not let through. |
| Your own services on public addresses | `PublicAddressesOnly` cannot know them. Its list of public-looking addresses that clouds answer internally is never complete either. |
