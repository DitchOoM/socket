---
title: Connecting to addresses strangers give you
---

# Connecting to addresses strangers give you

A link preview or a webhook connects to where somebody else says. Without a check, that somebody can point it at
`http://169.254.169.254/`, at a database on your private network, or at a name that resolves to either (server-side request forgery). A
dial check decides about the address that is really dialled, right before the dial:

```kotlin
val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
connectTcp(Dial("169.254.169.254", 80), ClientTls.Plaintext, config = config) { }.fold(
    { println("connected") },
    { why -> println(why) }, // NotOpened.NotAllowed.DialRefused, with DialRefusal.NotPublic(LinkLocal)
)
```

- **Every address is asked about, IP literals included**, on every attempt of every connect made with the config: TCP, QUIC and
  `openUdp`. A name that resolves to something else a moment later is judged again, by its new address.
- **Only allowed addresses are dialled.** `Connect.NotAllowed` is the answer when every address was refused; when some were allowed, it is
  what dialing those came to. An observer sees each refused address as an attempt either way.
- **A check that throws refuses.**
- **A check belongs to the config.** An HTTP client keeps its connections to itself, so one never uses a connection another config dialled.
  If your app follows a redirect to another origin with a client of its own, build that client with the checked config too.

## Do not show the refusal to the stranger

The failure says which address a name came to: "Not allowed to connect (NotPublic(Private)): 10.3.4.5:80 for db.internal". That tells
whoever sent the name which of your internal names exist and where they are. Log it, and answer the stranger with one text for everything:

```kotlin top
fun answerToTheStranger(why: Failure): String {
    println("preview failed: $why") // your log
    return "This link cannot be previewed."
}
```

## Your own check

```kotlin
val denied = setOf(IpAddress("192.0.2.10"), IpAddress("2606:4700:4700::1111"))
val notThere =
    DialCheck { dial ->
        if (dial.address.ip.untranslated() in denied) {
            DialAnswer.Refuse(DialRefusal.Stated("on the deny list"))
        } else {
            DialAnswer.Allow
        }
    }
val config = TransportConfig.Default.withDialCheck(notThere)
```

Compare `untranslated()`, not the address. `::ffff:192.0.2.10`, `64:ff9b::c000:20a` and `2002:c000:20a::` all stand for `192.0.2.10`, and
`2606:4700:4700::1111%1` is `2606:4700:4700::1111` with an interface zone written after it.

A check is given a `DialCandidate`: the `address` that is dialled, the `target` your code asked for, and the `transport` that dials. One
host of your own may be private while every other must be public:

```kotlin
val own = Host("build.example.com")
val ownOrPublic =
    DialCheck { dial ->
        if (dial.target.identity == own) DialAnswer.Allow else DialCheck.PublicAddressesOnly.check(dial)
    }
val config = TransportConfig.Default.withDialCheck(ownOrPublic)
```

The check runs on a worker thread and may block briefly. `IpAddress.kind` says what an address is for (`IpKind.Private`,
`IpKind.LinkLocal`, ...).

## When the check is slow

| Transport | How long the check may take | What the connect fails with |
|---|---|---|
| TCP, `openUdp` | one `connectTimeout` for each address; the dial that follows has its own, so one attempt can take twice as long | `Timeout.CheckingAddress` |
| QUIC | what is left of the connect's one timeout, which covers the name, the check and the handshake | `Timeout.CheckingAddress` |

Nothing is dialled after it. The check itself is not interrupted: one that never returns keeps its worker thread.

## What it does not see

| Where | What happens |
|---|---|
| The name lookup | A name is resolved before its addresses are checked. A stranger's name makes your resolver ask for anything, internal names included. |
| `bindUdp` | Only `openUdp` is checked. A `send` on a channel from `bindUdp` names its own peer and is never asked about. |
| `Quiche.connectOver` | It takes a socket and an address of yours and no config, so no check is asked. |
| A proxy | The check is asked about the address your code connects to. If that is a proxy, where the proxy connects is the proxy's to decide. |
| Apple, TCP | With a check the library resolves the name itself and dials the address, instead of leaving both to Network.framework. TLS still sends and verifies the name. A system proxy or VPN that is chosen by domain name does not see the name and is bypassed. Without a check nothing changes. |
| WebTransport in a browser | The browser does not say which address it dials. A connect with a check is refused (`SessionNotOpened.BadSetup.DialCheckNotPossible`), not let through. |
| Your own services on public addresses | `PublicAddressesOnly` cannot know them. Its list of public-looking addresses that clouds answer internally is never complete either. |
| Changes in the address registries | `IpKind` follows the IANA special-purpose registries of 2026-12-22. An address can change its kind with an update of this library. |

### NAT64: IPv6 addresses that reach private IPv4 ones

On a network with a NAT64, an IPv6 address can stand for an IPv4 one, a private one too. The well-known prefix `64:ff9b::/96` is always
recognised. A prefix of the network's own looks like any public address:

- **Android and Apple** look for it, best effort. For each public IPv6 address the check allowed, the system's resolver is asked for
  `ipv4only.arpa` (RFC 7050; the system caches the answer). When that shows a prefix the address is in, the check is asked about the IPv4
  address as well. It is **not found**, and the address is dialled, when the resolver does not go through the network's own DNS (private or
  encrypted DNS) or when the network announces its prefix only in router advertisements (RFC 8781).
- `ipv4only.arpa` has two IPv4 addresses everywhere, so only an answer with them says that a network translates nothing. After any other
  answer the address is refused (`DialRefusal.TranslationUnknown`), also after "no such name", which on these systems is how a DNS server that
  fails is told. On a network whose resolver is broken, or does not know the name, no IPv6 address is dialled while a check is set. A resolver
  that answers for IPv4 and fails for IPv6 alone cannot be told from a network without a prefix.
- **Android on a network that has IPv6 only and no NAT64:** Android asks for IPv4 addresses only where it has a way to send IPv4, so the two
  addresses never come and no IPv6 address is dialled while a check is set. With a NAT64 the network's IPv6 answer or Android's own
  translation (464XLAT) gives them. If your app must work there, dial the hosts
  of your own with a config that has no check.
- `TranslationUnknown` is the network's answer, not the check's: it has the kind of the lookup that failed (`NoConnection`, or `Offline` without a network), so a session with a reconnect plan dials on at
  its usual pace. Every other refusal is `Declined`.
- **The JVM, Linux and Node do not look.** If your servers are on an IPv6-only network whose NAT64 has its own prefix, refuse that prefix in
  a check of your own.
